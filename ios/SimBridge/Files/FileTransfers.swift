import Foundation
import Observation
import SimBridgeLink
import SimBridgeProtocol

/// Files between the two phones (files.md). Always begun by a user and accepted by the other phone's user; only the receiver asks for bytes.
/// Nothing here logs: not a name, not a size.
@Observable
final class FileTransfers {
    struct Timing: Sendable {
        var retry: Duration = .seconds(3)
    }

    enum AddProblem: Equatable, Sendable { case tooLarge, empty, unreadable, noSpace, tooMany, notKept }

    /// Newest first.
    private(set) var transfers: [FileTransfer] = []
    /// The Android app does not know files yet.
    private(set) var needsUpdate = false
    /// Copies are being made.
    private(set) var preparing = 0
    /// Over Bluetooth, and a call is live.
    private(set) var isBlockedByCall = false
    /// One is moving right now.
    private(set) var isMoving = false { didSet { if oldValue != isMoving { onMoving(isMoving) } } }

    @ObservationIgnored let gate: PullGate
    @ObservationIgnored private let link: any LinkService
    @ObservationIgnored let disk: FileDisk
    @ObservationIgnored private let inbox: ShareInbox
    @ObservationIgnored private let timing: Timing
    @ObservationIgnored private let now: () -> Date
    @ObservationIgnored var onMoving: (Bool) -> Void = { _ in }
    /// A file waits for the user's yes.
    @ObservationIgnored var onOffered: (FileTransfer) -> Void = { _ in }
    @ObservationIgnored var onArrived: (FileTransfer) -> Void = { _ in }
    /// Nobody needs to be told about it any more.
    @ObservationIgnored var onSettled: (FileTransfer.ID) -> Void = { _ in }

    @ObservationIgnored private var isLoaded = false
    @ObservationIgnored private var loading: Task<Void, Never>?
    @ObservationIgnored private var sessionTask: Task<Void, Never>?
    @ObservationIgnored private var pump: Task<Void, Never>?
    @ObservationIgnored private var answering: [UInt64: Int] = [:]
    @ObservationIgnored private var offeredOn: [FileTransfer.ID: UInt64] = [:]
    @ObservationIgnored private var movingUntil: Task<Void, Never>?
    @ObservationIgnored private var isDraining = false
    /// Grows when everything is forgotten.
    @ObservationIgnored private var generation = 0
    @ObservationIgnored var isPaired = false { didSet { if oldValue != isPaired { inbox.setPaired(isPaired) } } }

    private static let kept = 60

    init(link: any LinkService, gate: PullGate, disk: FileDisk, inbox: ShareInbox, timing: Timing = Timing(), now: @escaping () -> Date = { .now }) {
        self.link = link
        self.gate = gate
        self.disk = disk
        self.inbox = inbox
        self.timing = timing
        self.now = now
    }

    var waiting: [FileTransfer] { transfers.filter { $0.isIncoming && $0.state == .asking } }
    var underWay: [FileTransfer] { transfers.filter { !$0.isOver && !($0.isIncoming && $0.state == .asking) } }
    var over: [FileTransfer] { transfers.filter(\.isOver) }

    private func index(_ id: FileTransfer.ID) -> Int? { transfers.firstIndex { $0.id == id } }

    // MARK: - The list

    /// After the first unlock. Safe to repeat.
    func load() async {
        if isLoaded { return }
        if loading == nil {
            loading = Task {
                let generation = generation
                guard let saved = try? await disk.load(), generation == self.generation else { return loading = nil }
                var known: [FileTransfer] = []
                for var transfer in saved where !transfers.contains(where: { $0.id == transfer.id }) {
                    if transfer.isIncoming, !transfer.isOver { transfer.received = min(await disk.received(transfer.id), transfer.size) }
                    known.append(transfer)
                }
                transfers = (transfers + known).sorted { $0.createdAt > $1.createdAt }
                isLoaded = true
                sweep()
                await disk.sweep(keeping: Set(transfers.filter { !$0.isOver }.map(\.id)))
            }
        }
        await loading?.value
    }

    @discardableResult
    private func save() async -> Bool { (try? await disk.save(transfers)) != nil }

    private func sweep() {
        let now = now()
        for index in transfers.indices where !transfers[index].isOver {
            let age = now.timeIntervalSince(transfers[index].movedAt)
            let limit = transfers[index].state == .queued ? FileRules.inboxKept : FileRules.idle
            if age > limit { end(index, .expired, tell: transfers[index].state != .queued) }
        }
        let over = transfers.filter { $0.isOver && !$0.needsTelling }
        if over.count > Self.kept {
            let dropped = Set(over.suffix(over.count - Self.kept).map(\.id))
            transfers.removeAll { dropped.contains($0.id) }
        }
    }

    // MARK: - The user

    /// A copy is made and hashed first; then it is offered, now or at the next connection.
    @discardableResult
    func add(_ source: URL, name: String, type: String = "", moving: Bool = false) async -> AddProblem? {
        await load()
        let mine = transfers.filter { !$0.isIncoming && !$0.isOver }
        guard mine.count < FileRules.maximumWaiting else { return .tooMany }
        let id = UUID().uuidString
        let generation = generation
        preparing += 1
        let taken = await disk.take(source, as: id, moving: moving)
        preparing -= 1
        guard generation == self.generation else {
            await disk.drop(id)
            return .notKept
        }
        switch taken {
        case .tooLarge: return .tooLarge
        case .empty: return .empty
        case .unreadable: return .unreadable
        case .noSpace: return .noSpace
        case .ok(let size, let sha):
            let name = FileRules.safeName(name)
            let transfer = FileTransfer(
                id: id, direction: .toPhone, name: name, type: type.isEmpty ? FileRules.mimeType(of: name) : type, size: size, sha256: sha,
                state: .queued, createdAt: now(), movedAt: now()
            )
            transfers.insert(transfer, at: 0)
            guard await save() else {
                transfers.removeAll { $0.id == id }
                await disk.drop(id)
                return .notKept
            }
            Task { await offer(id) }
            return nil
        }
    }

    func accept(_ id: FileTransfer.ID) async {
        await load()
        guard let index = index(id), transfers[index].isIncoming, transfers[index].state == .asking else { return }
        onSettled(id)
        guard await disk.hasRoom(for: transfers[index].size) else { return fail(id, .noSpace) }
        guard let index = self.index(id), transfers[index].state == .asking else { return }
        transfers[index].state = .running
        transfers[index].movedAt = now()
        await save()
        startPump()
    }

    func refuse(_ id: FileTransfer.ID) async {
        await load()
        guard let index = index(id), transfers[index].isIncoming, transfers[index].state == .asking else { return }
        end(index, .refused, tell: true)
    }

    func cancel(_ id: FileTransfer.ID) {
        guard let index = index(id), !transfers[index].isOver else { return }
        end(index, .cancelled, tell: transfers[index].state != .queued)
    }

    /// From the list only; a saved file stays.
    func forget(_ id: FileTransfer.ID) {
        guard let index = index(id), transfers[index].isOver else { return }
        if transfers[index].needsTelling { return }
        transfers.remove(at: index)
        Task { await save() }
    }

    func forgetAllOver() {
        transfers.removeAll { $0.isOver && !$0.needsTelling }
        Task { await save() }
    }

    /// Where a file that arrived is; nil when the user has removed it meanwhile.
    func savedFile(_ transfer: FileTransfer) -> URL? {
        transfer.savedName.flatMap { disk.exists($0) ? disk.saved($0) : nil }
    }

    /// What other apps shared. Whenever this app runs.
    func drainInbox() async {
        guard isPaired, !isDraining else { return }
        isDraining = true
        defer { isDraining = false }
        for item in inbox.items(now: now()) {
            if now().timeIntervalSince(item.date) > FileRules.inboxKept {
                inbox.remove(item)
                continue
            }
            switch await add(item.file, name: item.name, type: item.type, moving: true) {
            // Later, when there is room.
            case .tooMany, .noSpace, .notKept: return
            default: inbox.remove(item)
            }
        }
    }

    /// The pairing is over. What has arrived is the user's; the rest goes.
    func reset() {
        generation += 1
        sessionTask?.cancel()
        pump?.cancel()
        pump = nil
        loading?.cancel()
        loading = nil
        transfers = []
        offeredOn = [:]
        isMoving = false
        isLoaded = true
        needsUpdate = false
        inbox.erase()
        Task { await disk.eraseAll() }
    }

    // MARK: - Sessions

    /// The phone sends what it has to say about files on the active session, if it was asked there. Files themselves stay on Wi-Fi.
    func listen(on session: UInt64) {
        Task {
            var envelope = SBEnvelope()
            envelope.filesRequest = SBFilesRequest()
            guard case .fileList(let list)? = try? await link.request(envelope, onOpen: session, timeout: .seconds(15)).payload else { return }
            await load()
            apply(list)
        }
    }

    /// On every new session for files.
    func connected(_ session: UInt64) {
        isBlockedByCall = gate.isBlockedByCall
        sessionTask?.cancel()
        sessionTask = Task {
            await load()
            sweep()
            // Ends first: the phone then offers nothing that is over here.
            for id in transfers.filter(\.needsTelling).map(\.id) where !Task.isCancelled { await tell(id) }
            guard !Task.isCancelled else { return }
            await ask(session)
            guard !Task.isCancelled else { return }
            await drainInbox()
            for id in transfers.reversed().filter({ !$0.isIncoming && !$0.isOver }).map(\.id) where !Task.isCancelled { await offer(id) }
            startPump()
        }
    }

    /// What is there to fetch. Also tells the phone that this iPhone knows files.
    private func ask(_ session: UInt64) async {
        var envelope = SBEnvelope()
        envelope.filesRequest = SBFilesRequest()
        do {
            guard case .fileList(let list) = try await link.request(envelope, onOpen: session, timeout: .seconds(15)).payload else { return }
            needsUpdate = false
            apply(list)
        } catch LinkError.remote(.unsupported) {
            needsUpdate = true
        } catch {}
    }

    private func apply(_ list: SBFileList) {
        for offer in list.offers { take(offer) }
        for state in list.states { receive(state) }
        // What the phone does not have any more.
        let offered = Set(list.offers.map(\.transferID)).union(list.states.map(\.transferID))
        for transfer in transfers where transfer.isIncoming && !transfer.isOver && !offered.contains(transfer.id) {
            if let index = index(transfer.id) { end(index, transfer.state == .asking ? .expired : .failed, .sourceGone, tell: false) }
        }
    }

    // MARK: - From the phone

    func receive(_ offer: SBFileOffer) {
        Task {
            await load()
            take(offer)
        }
    }

    private func take(_ offer: SBFileOffer) {
        guard FileRules.isValid(id: offer.transferID), index(offer.transferID) == nil else { return }
        var transfer = FileTransfer(
            id: offer.transferID, direction: .fromPhone, name: FileRules.safeName(offer.name), type: String(offer.contentType.prefix(100)),
            size: Int64(clamping: offer.size), sha256: offer.sha256, state: .asking, createdAt: now(), movedAt: now()
        )
        let problem: FileTransfer.Failure? = if offer.size == 0 || offer.sha256.count != 32 { .other }
            else if offer.size > UInt64(FileRules.largest) { .tooLarge }
            else if waiting.count + underWay.count >= 4 * FileRules.maximumWaiting { .tooMany } else { nil }
        if let problem {
            transfer.state = .failed
            transfer.failure = problem
            transfer.needsTelling = true
        }
        transfers.insert(transfer, at: 0)
        Task { await save() }
        if problem == nil { onOffered(transfer) } else { Task { await tell(transfer.id) } }
    }

    /// Where a transfer stands at the phone.
    func receive(_ state: SBFileState) {
        guard let index = index(state.transferID), !transfers[index].isOver, let new = FileTransfer.State(state.state) else { return }
        if transfers[index].isIncoming {
            // Only its end counts: what is here, this iPhone knows itself. DONE came from here.
            guard new.isOver, new != .done else { return }
            return end(index, new, state.failure == .unspecified ? nil : .init(state.failure), tell: false)
        }
        guard !new.isOver else {
            if new == .done { transfers[index].received = transfers[index].size }
            return end(index, new, state.failure == .unspecified ? nil : .init(state.failure), tell: false)
        }
        if transfers[index].state != new {
            transfers[index].state = new
            Task { await save() }
        }
        let received = min(Int64(clamping: state.received), transfers[index].size)
        if received != transfers[index].received {
            transfers[index].received = received
            transfers[index].movedAt = now()
            moved()
        }
    }

    /// The phone asks for a piece of what was offered to it.
    func answer(_ pull: SBFilePull, _ message: LinkMessage) async {
        func refuse(_ code: SBError.Code) async { await message.refuse?(code) }
        let window = message.transport == .wifi && !gate.isInCall ? 2 : 1
        guard !pull.transferID.isEmpty, pull.mmsPartID == 0, pull.appID.isEmpty, !pull.thumbnail, pull.length >= 1,
              Int(pull.length) <= FileRules.pieceLimit(message.transport), pull.offset <= UInt64(FileRules.largest),
              answering[message.session, default: 0] < window else { return await refuse(.invalidArgument) }
        if gate.isInCall, message.transport == .bluetooth { return await refuse(.busy) }
        answering[message.session, default: 0] += 1
        defer {
            answering[message.session, default: 1] -= 1
            if answering[message.session] == 0 { answering[message.session] = nil }
        }
        await load()
        guard let index = index(pull.transferID), !transfers[index].isIncoming, !transfers[index].isOver else { return await refuse(.notFound) }
        let transfer = transfers[index]
        guard Int64(pull.offset) < transfer.size else { return await refuse(.invalidArgument) }
        let wanted = gate.isInCall ? min(Int(pull.length), FileRules.pieceInCall) : Int(pull.length)
        let length = Int(min(Int64(wanted), transfer.size - Int64(pull.offset)))
        guard let data = await disk.read(transfer.id, offset: Int64(pull.offset), length: length), data.count == length else {
            await refuse(.notFound)
            return fail(transfer.id, .sourceGone)
        }
        var reply = SBEnvelope()
        reply.fileChunk.offset = pull.offset
        reply.fileChunk.data = data
        reply.fileChunk.total = UInt64(transfer.size)
        await message.reply?(reply)
        guard let index = self.index(transfer.id), !transfers[index].isOver else { return }
        // Asked for, so it has what is before.
        if transfers[index].state != .running {
            transfers[index].state = .running
            Task { await save() }
        }
        transfers[index].received = max(transfers[index].received, Int64(pull.offset))
        transfers[index].movedAt = now()
        moved()
    }

    private func moved() {
        isMoving = true
        movingUntil?.cancel()
        movingUntil = Task {
            try? await Task.sleep(for: .seconds(4))
            if !Task.isCancelled, pump == nil { isMoving = false }
        }
    }

    // MARK: - To the phone

    private func offer(_ id: FileTransfer.ID) async {
        guard !needsUpdate, let session = gate.session, offeredOn[id] != session, let index = index(id), !transfers[index].isIncoming, !transfers[index].isOver else { return }
        offeredOn[id] = session
        let transfer = transfers[index]
        var envelope = SBEnvelope()
        envelope.fileOffer.transferID = transfer.id
        envelope.fileOffer.name = transfer.name
        envelope.fileOffer.contentType = transfer.type
        envelope.fileOffer.size = UInt64(transfer.size)
        envelope.fileOffer.sha256 = transfer.sha256
        do {
            guard case .fileState(let state) = try await link.request(envelope, onOpen: session, timeout: .seconds(15)).payload else { return }
            if transfers.first(where: { $0.id == id })?.state == .queued, let index = self.index(id) {
                transfers[index].state = .asking
                transfers[index].movedAt = now()
                await save()
            }
            receive(state)
        } catch LinkError.remote(.unsupported) {
            needsUpdate = true
        } catch LinkError.remote(.busy) {
            again(id, session)
        } catch LinkError.remote {
            fail(id, .other, tell: false)
        } catch {
            // The next session offers it again.
            if offeredOn[id] == session { offeredOn[id] = nil }
            if gate.session == session { again(id, session) }
        }
    }

    private func again(_ id: FileTransfer.ID, _ session: UInt64) {
        offeredOn[id] = nil
        Task {
            try? await Task.sleep(for: timing.retry)
            if gate.session == session { await offer(id) }
        }
    }

    // MARK: - Pulling

    func callsChanged(isLive: Bool) {
        gate.isInCall = isLive
        isBlockedByCall = gate.isBlockedByCall
        if !isLive { startPump() }
    }

    private func next() -> FileTransfer? {
        transfers.last { $0.isIncoming && ($0.state == .running || $0.state == .waitingForWifi) && canMove($0) }
    }

    private func canMove(_ transfer: FileTransfer) -> Bool {
        guard gate.session != nil else { return false }
        return gate.transport == .wifi || transfer.size <= FileRules.largestOverBluetooth
    }

    private func startPump() {
        // What is too large for Bluetooth says so while only that is there.
        for index in transfers.indices where transfers[index].isIncoming && gate.session != nil {
            if transfers[index].state == .running, !canMove(transfers[index]) { transfers[index].state = .waitingForWifi }
            if transfers[index].state == .waitingForWifi, canMove(transfers[index]) { transfers[index].state = .running }
        }
        guard pump == nil, next() != nil, !gate.isBlockedByCall else { return }
        isMoving = true
        let generation = generation
        pump = Task {
            await BackgroundTime.run("files") {
                while !Task.isCancelled, generation == self.generation, let transfer = next() {
                    guard await fetch(transfer.id) else { break }
                }
            }
            guard generation == self.generation else { return }
            pump = nil
            isMoving = false
            await save()
            // A session may have come while the last piece gave up.
            guard next() != nil, !gate.isBlockedByCall else { return }
            try? await Task.sleep(for: timing.retry)
            startPump()
        }
    }

    /// Until the file is whole or over. False: not now.
    private func fetch(_ id: FileTransfer.ID) async -> Bool {
        while let index = index(id), transfers[index].state == .running, !Task.isCancelled {
            let transfer = transfers[index]
            guard canMove(transfer) else { return true }
            if transfer.received >= transfer.size {
                await finish(transfer)
                return true
            }
            let length = Int64(gate.pieceLimit)
            var offsets = [transfer.received]
            if gate.window > 1, transfer.received + length < transfer.size { offsets.append(transfer.received + length) }
            let answers = await pieces(of: transfer, at: offsets, length: length)
            var expected = transfer.received
            for (offset, answer) in zip(offsets, answers) {
                guard let index = self.index(id), transfers[index].state == .running else { return true }
                switch answer {
                case .success(let chunk):
                    // One before it was shorter: this one is asked for again.
                    guard offset == expected else { continue }
                    guard !chunk.data.isEmpty, Int64(clamping: chunk.total) == transfer.size, expected + Int64(chunk.data.count) <= transfer.size else {
                        fail(id, .damaged)
                        return true
                    }
                    do {
                        try await disk.append(chunk.data, to: id, at: expected)
                    } catch {
                        fail(id, await disk.hasRoom(for: 0) ? .storage : .noSpace)
                        return true
                    }
                    expected += Int64(chunk.data.count)
                    progress(id, expected)
                case .failure(let problem):
                    switch problem {
                    case .gone:
                        fail(id, .sourceGone, tell: false)
                        return true
                    case .wrong:
                        fail(id, .damaged)
                        return true
                    case .busy, .interrupted:
                        try? await Task.sleep(for: timing.retry)
                    case .notAllowed, .needsUpdate:
                        fail(id, .sourceGone)
                        return true
                    case .notConnected, .call:
                        return false
                    }
                }
            }
        }
        return true
    }

    private func pieces(of transfer: FileTransfer, at offsets: [Int64], length: Int64) async -> [Result<SBFileChunk, PullGate.Problem>] {
        func piece(_ offset: Int64) async -> Result<SBFileChunk, PullGate.Problem> {
            var pull = SBFilePull()
            pull.transferID = transfer.id
            pull.offset = UInt64(offset)
            pull.length = UInt32(min(length, transfer.size - offset))
            do throws(PullGate.Problem) { return .success(try await gate.pull(pull)) } catch { return .failure(error) }
        }
        guard offsets.count > 1 else { return [await piece(offsets[0])] }
        async let first = piece(offsets[0])
        async let second = piece(offsets[1])
        return await [first, second]
    }

    private func progress(_ id: FileTransfer.ID, _ received: Int64) {
        guard let index = index(id) else { return }
        transfers[index].received = received
        transfers[index].movedAt = now()
    }

    private func finish(_ transfer: FileTransfer) async {
        switch await disk.publish(transfer.id, name: transfer.name, size: transfer.size, sha256: transfer.sha256) {
        case .saved(let name):
            guard let index = index(transfer.id) else { return }
            transfers[index].savedName = name
            end(index, .done, tell: true)
            onArrived(transfers.first { $0.id == transfer.id } ?? transfer)
        case .damaged: fail(transfer.id, .damaged)
        case .failed: fail(transfer.id, .storage)
        }
    }

    // MARK: - Ends

    private func fail(_ id: FileTransfer.ID, _ failure: FileTransfer.Failure, tell: Bool = true) {
        if let index = index(id) { end(index, .failed, failure, tell: tell) }
    }

    private func end(_ index: Int, _ state: FileTransfer.State, _ failure: FileTransfer.Failure? = nil, tell: Bool) {
        guard !transfers[index].isOver else { return }
        let id = transfers[index].id
        transfers[index].state = state
        transfers[index].failure = failure
        transfers[index].movedAt = now()
        transfers[index].needsTelling = tell
        onSettled(id)
        Task {
            await disk.drop(id)
            await save()
            if tell { await self.tell(id) }
        }
    }

    /// Until the phone knows; again on the next session.
    private func tell(_ id: FileTransfer.ID) async {
        guard let session = gate.session, let index = index(id), transfers[index].needsTelling else { return }
        var envelope = SBEnvelope()
        envelope.filesRequest.end.transferID = id
        envelope.filesRequest.end.state = transfers[index].state.message
        envelope.filesRequest.end.failure = transfers[index].failure?.message ?? .unspecified
        do {
            _ = try await link.request(envelope, onOpen: session, timeout: .seconds(15))
        } catch LinkError.remote {
            // It does not know it any more, and needs to know nothing.
        } catch {
            return
        }
        guard let index = self.index(id) else { return }
        transfers[index].needsTelling = false
        await save()
    }

    #if DEBUG
    func useSample(_ sample: [FileTransfer]) {
        isLoaded = true
        transfers = sample
    }
    #endif
}
