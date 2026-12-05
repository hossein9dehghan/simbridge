import AudioToolbox
import AVFAudio
import SimBridgeProtocol

/// The system's voice unit: microphone and speaker of a call with echo cancellation, both at 16 kHz mono whatever the
/// hardware does. `AVAudioEngine` with voice processing stops itself about 100 ms after each start on iOS 27, which says
/// "configuration changed"; this does not.
nonisolated final class VoiceUnit {
    struct Failure: Error { let step: String, status: OSStatus }

    private let unit: AudioUnit
    private let io: IO
    private var isInitialized = false

    /// What the hardware's thread uses.
    private final class IO {
        let pump: SoundPump
        let unit: AudioUnit
        let buffer = UnsafeMutablePointer<Float>.allocate(capacity: IO.capacity)
        static let capacity = 4096

        init(_ pump: SoundPump, unit: AudioUnit) {
            self.pump = pump
            self.unit = unit
        }

        deinit { buffer.deallocate() }
    }

    /// Without the microphone only the speaker is opened: the voice unit cannot run without it.
    init(_ pump: SoundPump, usesMicrophone: Bool) throws(Failure) {
        var description = AudioComponentDescription(
            componentType: kAudioUnitType_Output,
            componentSubType: usesMicrophone ? kAudioUnitSubType_VoiceProcessingIO : kAudioUnitSubType_RemoteIO,
            componentManufacturer: kAudioUnitManufacturer_Apple, componentFlags: 0, componentFlagsMask: 0
        )
        var instance: AudioUnit?
        guard let component = AudioComponentFindNext(nil, &description) else { throw Failure(step: "find", status: -1) }
        let status = AudioComponentInstanceNew(component, &instance)
        guard status == noErr, let instance else { throw Failure(step: "new", status: status) }
        unit = instance
        io = IO(pump, unit: instance)
        do throws(Failure) {
            try configure(usesMicrophone: usesMicrophone)
        } catch {
            AudioComponentInstanceDispose(instance)
            throw error
        }
    }

    private func configure(usesMicrophone: Bool) throws(Failure) {
        var format = AudioStreamBasicDescription(
            mSampleRate: Double(PCM.sampleRate), mFormatID: kAudioFormatLinearPCM,
            mFormatFlags: kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked | kAudioFormatFlagIsNonInterleaved,
            mBytesPerPacket: 4, mFramesPerPacket: 1, mBytesPerFrame: 4, mChannelsPerFrame: 1, mBitsPerChannel: 32, mReserved: 0
        )
        let formatSize = UInt32(MemoryLayout<AudioStreamBasicDescription>.size)
        var most = UInt32(IO.capacity)
        try check("slice", AudioUnitSetProperty(unit, kAudioUnitProperty_MaximumFramesPerSlice, kAudioUnitScope_Global, 0, &most, 4))
        try check("speaker format", AudioUnitSetProperty(unit, kAudioUnitProperty_StreamFormat, kAudioUnitScope_Input, 0, &format, formatSize))
        let context = Unmanaged.passUnretained(io).toOpaque()
        let callbackSize = UInt32(MemoryLayout<AURenderCallbackStruct>.size)
        var render = AURenderCallbackStruct(inputProc: Self.render, inputProcRefCon: context)
        try check("speaker", AudioUnitSetProperty(unit, kAudioUnitProperty_SetRenderCallback, kAudioUnitScope_Input, 0, &render, callbackSize))
        guard usesMicrophone else { return }
        var on: UInt32 = 1
        try check("enable", AudioUnitSetProperty(unit, kAudioOutputUnitProperty_EnableIO, kAudioUnitScope_Input, 1, &on, 4))
        try check("microphone format", AudioUnitSetProperty(unit, kAudioUnitProperty_StreamFormat, kAudioUnitScope_Output, 1, &format, formatSize))
        var capture = AURenderCallbackStruct(inputProc: Self.capture, inputProcRefCon: context)
        try check("microphone", AudioUnitSetProperty(unit, kAudioOutputUnitProperty_SetInputCallback, kAudioUnitScope_Global, 1, &capture, callbackSize))
    }

    func start() throws(Failure) {
        try check("initialize", AudioUnitInitialize(unit))
        isInitialized = true
        try check("start", AudioOutputUnitStart(unit))
    }

    /// Returns when the hardware's thread is done with it.
    func stop() {
        guard isInitialized else { return }
        isInitialized = false
        AudioOutputUnitStop(unit)
        AudioUnitUninitialize(unit)
    }

    deinit {
        stop()
        AudioComponentInstanceDispose(unit)
    }

    private func check(_ step: String, _ status: OSStatus) throws(Failure) {
        if status != noErr { throw Failure(step: step, status: status) }
    }

    private static let render: AURenderCallback = { context, _, _, _, count, data in
        guard let buffers = data.map(UnsafeMutableAudioBufferListPointer.init) else { return noErr }
        let io = Unmanaged<IO>.fromOpaque(context).takeUnretainedValue()
        for buffer in buffers {
            guard let samples = buffer.mData?.assumingMemoryBound(to: Float.self) else { continue }
            io.pump.render(into: samples, count: min(Int(count), Int(buffer.mDataByteSize) / 4))
        }
        return noErr
    }

    private static let capture: AURenderCallback = { context, flags, time, bus, count, _ in
        let io = Unmanaged<IO>.fromOpaque(context).takeUnretainedValue()
        guard count <= UInt32(IO.capacity) else { return noErr }
        var list = AudioBufferList(mNumberBuffers: 1, mBuffers: AudioBuffer(mNumberChannels: 1, mDataByteSize: count * 4, mData: io.buffer))
        let status = AudioUnitRender(io.unit, flags, time, bus, count, &list)
        if status == noErr { io.pump.capture(io.buffer, count: Int(count)) }
        return status
    }
}
