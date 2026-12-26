import SwiftUI

@main
struct GeocacheApp: App {
    private let model = Result { try GeocacheModel() }
    @State private var location = LocationProvider()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            switch model {
            case .success(let model):
                RootView()
                    .environment(model)
                    .environment(location)
                    .task { await model.run() }
                    .task { location.start() }
                    .onChange(of: scenePhase) { _, phase in
                        if phase == .active { Task { await model.resume() } }
                    }
            case .failure(let error):
                ContentUnavailableView("Could not start", systemImage: "exclamationmark.triangle", description: Text(error.localizedDescription))
            }
        }
    }
}

struct RootView: View {
    var body: some View {
        TabView {
            MapScreen().tabItem { Label("Map", systemImage: "map") }
            ListScreen().tabItem { Label("Caches", systemImage: "list.bullet") }
            ProfileScreen().tabItem { Label("Me", systemImage: "person") }
        }
    }
}
