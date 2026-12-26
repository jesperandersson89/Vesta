import CoreLocation
import Observation

@MainActor
@Observable
final class LocationProvider: NSObject, CLLocationManagerDelegate {
    private(set) var location: CLLocation?
    private(set) var isDenied = false

    private let manager = CLLocationManager()

    func start() {
        manager.delegate = self
        manager.requestWhenInUseAuthorization()
        manager.startUpdatingLocation()
    }

    /// Nil until the phone knows where it is.
    func distance(to cache: Geocache) -> CLLocationDistance? {
        location?.distance(from: CLLocation(latitude: cache.latitude, longitude: cache.longitude))
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let latest = locations.last else { return }
        MainActor.assumeIsolated { location = latest }
    }

    nonisolated func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        let status: CLAuthorizationStatus = manager.authorizationStatus
        MainActor.assumeIsolated { isDenied = status == .denied || status == .restricted }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didFailWithError error: any Error) {
        // Temporary: the manager keeps trying, and a refusal arrives as an authorization change.
    }
}
