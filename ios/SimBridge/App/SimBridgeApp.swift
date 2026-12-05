import SwiftUI

@main
struct SimBridgeApp: App {
    @UIApplicationDelegateAdaptor private var delegate: AppDelegate
    @Environment(\.scenePhase) private var scenePhase

    init() {
        UIAppearanceSetup.apply()
    }

    var body: some Scene {
        WindowGroup {
            RootView()
                .environment(delegate.services.model)
                .tint(Palette.accent)
                .softEdges()
        }
        .commands { AppCommands(model: delegate.services.model) }
        .onChange(of: scenePhase, initial: true) {
            delegate.services.model.sceneChanged(isActive: scenePhase == .active, isBackground: scenePhase == .background)
        }
    }
}

/// Ink badges (paper in dark mode). `UITabBarItem.badgeColor` is ignored by the iOS 26 tab bar; the bar appearance is honored.
enum UIAppearanceSetup {
    static func apply() {
        // No background of its own: the bar's glass and the fade under it are the system's.
        let tabBar = UITabBarAppearance()
        for layout in [tabBar.stackedLayoutAppearance, tabBar.inlineLayoutAppearance, tabBar.compactInlineLayoutAppearance] {
            for state in [layout.normal, layout.selected] {
                state.badgeBackgroundColor = UIColor(named: "BrandFill")
                state.badgeTextAttributes = [.foregroundColor: UIColor(named: "OnBrand") ?? .systemBackground]
            }
        }
        UITabBar.appearance().standardAppearance = tabBar
        UITabBar.appearance().scrollEdgeAppearance = tabBar
    }
}
