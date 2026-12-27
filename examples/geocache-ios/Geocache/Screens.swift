import CoreLocation
import MapKit
import SwiftUI
import Vesta

struct MapScreen: View {
    @Environment(GeocacheModel.self) private var model
    @Environment(LocationProvider.self) private var location
    @State private var camera: MapCameraPosition = .userLocation(fallback: .automatic)
    @State private var selectedId: String?
    @State private var isHiding = false

    var body: some View {
        NavigationStack {
            Map(position: $camera, selection: $selectedId) {
                UserAnnotation()
                ForEach(model.caches) { cache in
                    Marker(
                        cache.name, systemImage: model.hasFound(cache) ? "checkmark" : "shippingbox.fill",
                        coordinate: CLLocationCoordinate2D(latitude: cache.latitude, longitude: cache.longitude)
                    )
                    .tint(model.isMine(cache) ? .orange : model.hasFound(cache) ? .green : .blue)
                    .tag(cache.id)
                }
            }
            .mapControls { MapUserLocationButton() }
            .navigationTitle("Geocache")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) { ConnectionBadge() }
                ToolbarItem(placement: .primaryAction) {
                    Button("Hide a cache", systemImage: "plus") { isHiding = true }
                }
            }
            .sheet(isPresented: $isHiding) { HideScreen() }
            .sheet(item: selection) { cache in NavigationStack { CacheScreen(cacheId: cache.id) }.presentationDetents([.medium, .large]) }
        }
    }

    private var selection: Binding<Geocache?> {
        Binding(get: { selectedId.flatMap { model.book.caches[$0] } }, set: { selectedId = $0?.id })
    }
}

struct ListScreen: View {
    @Environment(GeocacheModel.self) private var model
    @Environment(LocationProvider.self) private var location

    var body: some View {
        NavigationStack {
            List(nearestFirst) { cache in
                NavigationLink(value: cache.id) {
                    HStack {
                        Image(systemName: model.hasFound(cache) ? "checkmark.circle.fill" : "shippingbox")
                            .foregroundStyle(model.hasFound(cache) ? .green : .secondary)
                            .accessibilityHidden(true)
                        VStack(alignment: .leading) {
                            Text(cache.name)
                            Text(subtitle(cache)).font(.caption).foregroundStyle(.secondary)
                        }
                    }
                }
            }
            .overlay {
                if model.caches.isEmpty {
                    ContentUnavailableView("No caches yet", systemImage: "shippingbox", description: Text("Hide the first one from the map."))
                }
            }
            .navigationTitle("Caches")
            .navigationDestination(for: String.self) { CacheScreen(cacheId: $0) }
            .toolbar { ToolbarItem(placement: .topBarLeading) { ConnectionBadge() } }
        }
    }

    private var nearestFirst: [Geocache] {
        model.caches.sorted { (location.distance(to: $0) ?? .infinity) < (location.distance(to: $1) ?? .infinity) }
    }

    private func subtitle(_ cache: Geocache) -> String {
        let count: Int = model.finds(of: cache).count
        let finds: String = count == 1 ? "1 find" : "\(count) finds"
        return location.distance(to: cache).map { "\(formatted($0)) away, \(finds)" } ?? finds
    }
}

struct CacheScreen: View {
    @Environment(GeocacheModel.self) private var model
    @Environment(LocationProvider.self) private var location
    @Environment(\.dismiss) private var dismiss
    let cacheId: String
    @State private var code = ""
    @State private var note = ""
    @State private var problem: String?
    @State private var showsHint = false

    var body: some View {
        if let cache = model.book.caches[cacheId] { form(cache) } else { ContentUnavailableView("This cache is gone", systemImage: "shippingbox") }
    }

    private func form(_ cache: Geocache) -> some View {
        Form {
            Section {
                if let distance = location.distance(to: cache) { LabeledContent("Distance", value: formatted(distance)) }
                LabeledContent("Position", value: String(format: "%.5f, %.5f", cache.latitude, cache.longitude))
                if !cache.hint.isEmpty {
                    if showsHint { Text(cache.hint) } else { Button("Show the hint") { showsHint = true } }
                }
            }
            if model.isMine(cache) {
                Section { Button("Remove this cache", role: .destructive) { perform { try await model.archive(cache) } then: { dismiss() } } }
            } else if model.hasFound(cache) {
                Section { Label("You found it", systemImage: "checkmark.circle.fill").foregroundStyle(.green) }
            } else {
                Section("Found it?") {
                    TextField("Code in the container", text: $code)
                        .textInputAutocapitalization(.characters)
                        .autocorrectionDisabled()
                        .monospaced()
                    TextField("A line for the log", text: $note)
                    Button("Log my find") { perform { try await model.logFind(of: cache, typedCode: code, note: note) } }
                        .disabled(code.isEmpty)
                }
            }
            if let problem { Section { Text(problem).foregroundStyle(.red) } }
            Section("Log") {
                ForEach(model.finds(of: cache)) { find in
                    VStack(alignment: .leading) {
                        Text(find.finderName.isEmpty ? "Someone" : find.finderName)
                        if !find.note.isEmpty { Text(find.note).font(.callout).foregroundStyle(.secondary) }
                    }
                }
                if model.finds(of: cache).isEmpty { Text("Nobody has found it yet.").foregroundStyle(.secondary) }
            }
        }
        .navigationTitle(cache.name)
    }

    private func perform(_ action: @escaping () async throws -> Void, then done: @escaping () -> Void = {}) {
        Task {
            do {
                try await action()
                problem = nil
                done()
            } catch {
                problem = error.localizedDescription
            }
        }
    }
}

struct HideScreen: View {
    @Environment(GeocacheModel.self) private var model
    @Environment(LocationProvider.self) private var location
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @State private var hint = ""
    @State private var code: FindCode?
    @State private var problem: String?

    var body: some View {
        NavigationStack {
            Form {
                if let code {
                    Section {
                        Text(code.text).font(.title2.monospaced().bold()).textSelection(.enabled).accessibilityIdentifier("find-code")
                    } header: {
                        Text("Write this on a note in the container")
                    } footer: {
                        Text("Whoever finds it needs the code. It is not saved anywhere, so write it down before you close this.")
                    }
                } else {
                    Section {
                        TextField("Name", text: $name)
                        TextField("Hint", text: $hint)
                    } footer: {
                        Text(place)
                    }
                    if let problem { Section { Text(problem).foregroundStyle(.red) } }
                }
            }
            .navigationTitle(code == nil ? "Hide a cache" : "Cache hidden")
            .navigationBarTitleDisplayMode(.inline)
            .interactiveDismissDisabled(code != nil)
            .toolbar {
                if code == nil {
                    ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                    ToolbarItem(placement: .confirmationAction) {
                        Button("Hide here", action: hide).disabled(name.isEmpty || location.location == nil)
                    }
                } else {
                    ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } }
                }
            }
        }
    }

    private var place: String {
        if location.isDenied { return "Allow location access in Settings to hide a cache where you stand." }
        guard let here = location.location else { return "Finding out where you are..." }
        return "It will be placed where you stand, within about \(formatted(max(here.horizontalAccuracy, 1)))."
    }

    private func hide() {
        guard let here = location.location else { return }
        Task {
            do { code = try await model.hide(name: name, hint: hint, at: here.coordinate) } catch { problem = error.localizedDescription }
        }
    }
}

struct ProfileScreen: View {
    @Environment(GeocacheModel.self) private var model
    @State private var showsPhrase = false
    @State private var isRestoring = false

    var body: some View {
        @Bindable var model = model
        NavigationStack {
            Form {
                Section("Name in the log") { TextField("Nickname", text: $model.nickname) }
                Section("Score") {
                    LabeledContent("Found", value: "\(model.caches.filter(model.hasFound).count)")
                    LabeledContent("Hidden", value: "\(model.caches.filter(model.isMine).count)")
                }
                Section {
                    if showsPhrase {
                        Text(model.identity.recoveryPhrase).monospaced().textSelection(.enabled)
                    } else {
                        Button("Show recovery words") { showsPhrase = true }
                    }
                    Button("Use other recovery words") { isRestoring = true }
                } header: {
                    Text("Your identity")
                } footer: {
                    Text("There is no account and no password. These 24 words are the only way to get your caches and finds back on another phone, and anyone who has them can act as you.")
                }
                if let notice = model.notice { Section("Last message from the relay") { Text(notice) } }
            }
            .navigationTitle("Me")
            .toolbar { ToolbarItem(placement: .topBarLeading) { ConnectionBadge() } }
            .sheet(isPresented: $isRestoring) { RestoreScreen() }
        }
    }
}

struct RestoreScreen: View {
    @Environment(Session.self) private var session
    @Environment(\.dismiss) private var dismiss
    @State private var phrase = ""
    @State private var problem: String?

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("24 words", text: $phrase, axis: .vertical)
                        .lineLimit(4...)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .accessibilityIdentifier("recovery-words")
                } footer: {
                    Text("This phone then acts as that person. Write down the words of the identity it has now first, or it is gone for good.")
                }
                if let problem { Section { Text(problem).foregroundStyle(.red) } }
            }
            .navigationTitle("Restore")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) { Button("Restore", action: restore).disabled(phrase.isEmpty) }
            }
        }
    }

    private func restore() {
        Task {
            do { try await session.restoreIdentity(recoveryPhrase: phrase) } catch { problem = error.localizedDescription }
        }
    }
}

struct ConnectionBadge: View {
    @Environment(GeocacheModel.self) private var model

    var body: some View {
        switch model.connectionState {
        case .connected: Label("Online", systemImage: "circle.fill").labelStyle(.iconOnly).foregroundStyle(.green)
        case .connecting: ProgressView()
        case .disconnected: Label("Offline", systemImage: "wifi.slash").labelStyle(.iconOnly).foregroundStyle(.secondary)
        }
    }
}

private func formatted(_ distance: CLLocationDistance) -> String {
    Measurement(value: distance, unit: UnitLength.meters).formatted(.measurement(width: .abbreviated, usage: .road))
}
