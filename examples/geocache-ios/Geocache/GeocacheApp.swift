import Observation
import SwiftUI

@main
struct GeocacheApp: App {
    @State private var session = Session()
    @State private var location = LocationProvider()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            switch session.model {
            case .success(let model):
                RootView()
                    .environment(model)
                    .environment(session)
                    .environment(location)
                    .onChange(of: scenePhase) { _, phase in
                        if phase == .active { Task { await model.resume() } }
                    }
                    .onAppear { location.start() }
                    // Another identity starts with fresh screens.
                    .id(model.identity.clientId)
            case .failure(let error):
                ContentUnavailableView("Could not start", systemImage: "exclamationmark.triangle", description: Text(error.localizedDescription))
            }
        }
    }
}

/// Holds the model, which is made anew when the user switches to another identity.
@MainActor
@Observable
final class Session {
    private(set) var model = Session.start()

    func restoreIdentity(recoveryPhrase: String) async throws {
        try GeocacheModel.restoreIdentity(recoveryPhrase: recoveryPhrase)
        if case .success(let current) = model { await current.stop() }
        model = Self.start()
    }

    private static func start() -> Result<GeocacheModel, any Error> {
        Result {
            let model = try GeocacheModel()
            model.start()
            return model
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
