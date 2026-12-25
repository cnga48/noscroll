import XCTest
@testable import NoScrollCore

final class ServiceDailyLimitStateTests: XCTestCase {

    private func state(service: String = "instagram",
                       enabled: Bool = true,
                       limitSeconds: Int64 = 30 * 60,
                       dayKey: String = "2026-12-25",
                       sequence: Int64 = 1) -> ServiceDailyLimitState {
        ServiceDailyLimitState(serviceID: service,
                               dailyLimitEnabled: enabled,
                               dailyLimitSeconds: limitSeconds,
                               localDayKey: dayKey,
                               daySequence: sequence)
    }

    func testDisabledLimitDoesNotAccumulateUsage() {
        let initial = state(enabled: false)
        XCTAssertEqual(initial, initial.recordUsage(milliseconds: 60_000))
        XCTAssertFalse(initial.isLimitReached)
    }

    func testWarnsFiveMinutesBeforeLongLimitAndOnlyOncePerDay() {
        let atWarningThreshold = state().recordUsage(milliseconds: 25 * 60_000)
        XCTAssertTrue(atWarningThreshold.isWarningDue)

        let dismissed = atWarningThreshold.markWarningShown()
        XCTAssertFalse(dismissed.isWarningDue)
        XCTAssertEqual(atWarningThreshold.usedMilliseconds, dismissed.usedMilliseconds)
        XCTAssertEqual(25 * 60_000 + 1_000,
                       dismissed.recordUsage(milliseconds: 1_000).usedMilliseconds)
    }

    func testShortLimitWarnsNoEarlierThanHalfTheLimit() {
        let limit = state(limitSeconds: 8 * 60)
        XCTAssertFalse(limit.recordUsage(milliseconds: 3 * 60_000).isWarningDue)
        XCTAssertTrue(limit.recordUsage(milliseconds: 4 * 60_000).isWarningDue)
    }

    func testReachingLimitLocksOnlyThisServiceAndUsageStopsAfterLock() {
        let reached = state().recordUsage(milliseconds: 30 * 60_000)
        XCTAssertTrue(reached.isLimitReached)
        XCTAssertEqual("2026-12-25", reached.limitReachedDayKey)
        XCTAssertEqual(reached, reached.recordUsage(milliseconds: 60_000))
    }

    func testChangingLimitPreservesUsageAndReevaluatesLock() {
        let twentyMinutesUsed = state().recordUsage(milliseconds: 20 * 60_000)
        let lowered = twentyMinutesUsed.configureLimit(enabled: true, limitSeconds: 15 * 60)
        XCTAssertEqual(twentyMinutesUsed.usedMilliseconds, lowered.usedMilliseconds)
        XCTAssertTrue(lowered.isLimitReached)

        let raised = lowered.configureLimit(enabled: true, limitSeconds: 30 * 60)
        XCTAssertEqual(twentyMinutesUsed.usedMilliseconds, raised.usedMilliseconds)
        XCTAssertFalse(raised.isLimitReached)
    }

    func testDisablingAndReenablingLimitPreservesSameDayUsage() {
        let twentyMinutesUsed = state().recordUsage(milliseconds: 20 * 60_000)
        let disabled = twentyMinutesUsed.configureLimit(enabled: false, limitSeconds: 30 * 60)
        XCTAssertEqual(twentyMinutesUsed.usedMilliseconds, disabled.usedMilliseconds)
        XCTAssertFalse(disabled.isLimitReached)
        XCTAssertEqual(disabled, disabled.recordUsage(milliseconds: 60_000))

        let reenabled = disabled.configureLimit(enabled: true, limitSeconds: 15 * 60)
        XCTAssertEqual(twentyMinutesUsed.usedMilliseconds, reenabled.usedMilliseconds)
        XCTAssertTrue(reenabled.isLimitReached)
    }

    func testMidnightSplitKeepsFiveMinutesInEachDailyState() {
        let beforeMidnight = state().recordUsage(milliseconds: 5 * 60_000)
        XCTAssertEqual(5 * 60_000, beforeMidnight.usedMilliseconds)

        let afterMidnight = beforeMidnight
            .advance(to: ServiceDailyLimitDay(localDayKey: "2026-12-26", daySequence: 2))
            .recordUsage(milliseconds: 5 * 60_000)
        XCTAssertEqual("2026-12-26", afterMidnight.localDayKey)
        XCTAssertEqual(5 * 60_000, afterMidnight.usedMilliseconds)
        XCTAssertEqual(5 * 60_000, beforeMidnight.usedMilliseconds)
    }

    func testAdvancingDayResetsUsageWarningAndLockButKeepsLimitPreference() {
        let reachedAndDismissed = state(limitSeconds: 60)
            .recordUsage(milliseconds: 30_000)
            .markWarningShown()
            .recordUsage(milliseconds: 30_000)
        XCTAssertTrue(reachedAndDismissed.isLimitReached)

        let next = reachedAndDismissed.advance(
            to: ServiceDailyLimitDay(localDayKey: "2026-12-26", daySequence: 2))
        XCTAssertEqual(0, next.usedMilliseconds)
        XCTAssertNil(next.limitReachedDayKey)
        XCTAssertNil(next.warningShownDayKey)
        XCTAssertTrue(next.dailyLimitEnabled)
        XCTAssertEqual(60, next.dailyLimitSeconds)
        XCTAssertFalse(next.isLimitReached)
    }

    func testOlderOrSameDaySequenceCannotResetUsageOrReopenLock() {
        let reached = state(limitSeconds: 60, sequence: 10)
            .recordUsage(milliseconds: 60_000)

        let rolledBack = reached.advance(
            to: ServiceDailyLimitDay(localDayKey: "2026-12-24", daySequence: 9))
        let timezoneOrClockChanged = rolledBack.advance(
            to: ServiceDailyLimitDay(localDayKey: "2026-12-26", daySequence: 10))

        XCTAssertEqual(reached, rolledBack)
        XCTAssertEqual(reached, timezoneOrClockChanged)
        XCTAssertTrue(timezoneOrClockChanged.isLimitReached)
    }

    func testServicesKeepIndependentUsageAndWarningState() {
        let instagram = state().recordUsage(milliseconds: 25 * 60_000).markWarningShown()
        let youtube = state(service: "youtube").recordUsage(milliseconds: 10 * 60_000)

        XCTAssertEqual(25 * 60_000, instagram.usedMilliseconds)
        XCTAssertEqual(10 * 60_000, youtube.usedMilliseconds)
        XCTAssertFalse(instagram.isWarningDue)
        XCTAssertFalse(youtube.isWarningDue)
        XCTAssertNil(youtube.warningShownDayKey)
    }
}
