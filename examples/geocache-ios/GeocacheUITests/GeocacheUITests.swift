import XCTest

/// Hides a cache in the real app, then becomes another person. Needs location access and, for the last step, a relay at the build's relay URL.
final class GeocacheUITests: XCTestCase {
    @MainActor
    func testHideCacheAndRestoreAnotherIdentity() throws {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.descendants(matching: .any)["Online"].firstMatch.waitForExistence(timeout: 30), "Not connected to a relay")
        capture("map")

        let name = "Old oak \(Int.random(in: 1000...9999))"
        app.buttons["Hide a cache"].tap()
        let nameField = app.textFields["Name"]
        XCTAssertTrue(nameField.waitForExistence(timeout: 10))
        nameField.tap()
        nameField.typeText(name)
        app.textFields["Hint"].tap()
        app.textFields["Hint"].typeText("Look behind the roots")
        capture("hide")
        let hide = app.buttons["Hide here"]
        expectation(for: NSPredicate(format: "isEnabled == true"), evaluatedWith: hide)
        waitForExpectations(timeout: 30)
        hide.tap()
        XCTAssertTrue(app.staticTexts["find-code"].waitForExistence(timeout: 10))
        capture("code")
        app.buttons["Done"].tap()

        app.tabBars.buttons["Caches"].tap()
        let row = app.staticTexts[name]
        XCTAssertTrue(row.waitForExistence(timeout: 10))
        capture("list")
        row.tap()
        XCTAssertTrue(app.buttons["Remove this cache"].waitForExistence(timeout: 10))
        capture("cache")

        app.tabBars.buttons["Me"].tap()
        XCTAssertTrue(app.buttons["Show recovery words"].waitForExistence(timeout: 10))
        capture("me")

        // As someone else, the cache from before is still there, but it is not mine any more.
        app.buttons["Use other recovery words"].tap()
        let words = app.descendants(matching: .any)["recovery-words"].firstMatch
        XCTAssertTrue(words.waitForExistence(timeout: 10))
        words.tap()
        words.typeText(String(repeating: "abandon ", count: 23) + "art")
        capture("restore")
        app.buttons["Restore"].tap()
        XCTAssertTrue(app.tabBars.buttons["Caches"].waitForExistence(timeout: 20))
        app.tabBars.buttons["Caches"].tap()
        XCTAssertTrue(app.staticTexts[name].waitForExistence(timeout: 20))
        app.staticTexts[name].tap()
        XCTAssertTrue(app.buttons["Log my find"].waitForExistence(timeout: 10))
        capture("other")
    }

    @MainActor
    private func capture(_ name: String) {
        let attachment = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }
}
