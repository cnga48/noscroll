import Foundation

/// A logical daily period supplied by the platform layer.
///
/// `daySequence` advances only when the platform confirms a forward daily
/// boundary. A timezone or wall-clock change by itself must not advance it.
/// The sequence, rather than the formatted date, prevents a clock rollback from
/// reopening a limit that was already reached.
public struct ServiceDailyLimitDay: Codable, Equatable, Sendable {
    public let localDayKey: String
    public let daySequence: Int64

    public init(localDayKey: String, daySequence: Int64) {
        precondition(!localDayKey.isEmpty, "localDayKey must not be empty")
        precondition(daySequence >= 0, "daySequence must not be negative")
        self.localDayKey = localDayKey
        self.daySequence = daySequence
    }
}

/// Platform-independent daily limit state for one service.
///
/// This type does not read a clock or manage a timer. The platform supplies
/// measured duration pieces with `recordUsage` and explicit day boundaries with
/// `advance(to:)`. If an active interval crosses midnight, the caller must split
/// it and submit each piece to the corresponding day's state.
public struct ServiceDailyLimitState: Codable, Equatable, Sendable {
    public let serviceID: String
    public let dailyLimitEnabled: Bool
    public let dailyLimitSeconds: Int64
    public let localDayKey: String
    public let daySequence: Int64
    public let usedMilliseconds: Int64
    public let limitReachedDayKey: String?
    public let warningShownDayKey: String?

    public init(serviceID: String,
                dailyLimitEnabled: Bool,
                dailyLimitSeconds: Int64,
                localDayKey: String,
                daySequence: Int64,
                usedMilliseconds: Int64 = 0,
                limitReachedDayKey: String? = nil,
                warningShownDayKey: String? = nil) {
        precondition(!serviceID.isEmpty, "serviceID must not be empty")
        precondition(!localDayKey.isEmpty, "localDayKey must not be empty")
        precondition(daySequence >= 0, "daySequence must not be negative")
        precondition(dailyLimitSeconds >= 0, "dailyLimitSeconds must not be negative")
        precondition(usedMilliseconds >= 0, "usedMilliseconds must not be negative")
        precondition(!dailyLimitEnabled || dailyLimitSeconds > 0,
                     "an enabled daily limit must be greater than zero")
        precondition(dailyLimitSeconds <= Int64.max / 1_000,
                     "dailyLimitSeconds is too large")

        self.serviceID = serviceID
        self.dailyLimitEnabled = dailyLimitEnabled
        self.dailyLimitSeconds = dailyLimitSeconds
        self.localDayKey = localDayKey
        self.daySequence = daySequence
        self.usedMilliseconds = usedMilliseconds
        self.limitReachedDayKey = limitReachedDayKey
        self.warningShownDayKey = warningShownDayKey
    }

    private var limitMilliseconds: Int64 { dailyLimitSeconds * 1_000 }

    /// The limit lock is derived from the current limit and usage.
    public var isLimitReached: Bool {
        dailyLimitEnabled && dailyLimitSeconds > 0 && usedMilliseconds >= limitMilliseconds
    }

    /// The warning is due once the remaining time reaches the smaller of five
    /// minutes and half the configured limit. It is suppressed after dismissal
    /// for the rest of this logical day.
    public var isWarningDue: Bool {
        guard dailyLimitEnabled, !isLimitReached, warningShownDayKey != localDayKey else {
            return false
        }
        let remaining = limitMilliseconds - usedMilliseconds
        let warningLead = min(Self.fiveMinutesMilliseconds, limitMilliseconds / 2)
        return remaining > 0 && remaining <= warningLead
    }

    /// Adds a measured piece only while this service's daily limit is enabled.
    public func recordUsage(milliseconds: Int64) -> ServiceDailyLimitState {
        precondition(milliseconds >= 0, "usage duration must not be negative")
        guard dailyLimitEnabled, milliseconds > 0, !isLimitReached else { return self }

        let total = Int64.max - usedMilliseconds < milliseconds
            ? Int64.max
            : usedMilliseconds + milliseconds
        let reachedDay = total >= limitMilliseconds ? localDayKey : nil
        return replacing(usedMilliseconds: total, limitReachedDayKey: reachedDay)
    }

    /// Marks a due warning as dismissed/shown without changing usage.
    public func markWarningShown() -> ServiceDailyLimitState {
        guard isWarningDue else { return self }
        return replacing(warningShownDayKey: localDayKey)
    }

    /// Changes the limit preference while preserving today's usage. Disabling
    /// clears the lock; enabling or changing the threshold recalculates it.
    public func configureLimit(enabled: Bool,
                               limitSeconds: Int64) -> ServiceDailyLimitState {
        precondition(limitSeconds >= 0, "dailyLimitSeconds must not be negative")
        precondition(!enabled || limitSeconds > 0,
                     "an enabled daily limit must be greater than zero")
        precondition(limitSeconds <= Int64.max / 1_000, "dailyLimitSeconds is too large")

        let reachedDay = enabled && usedMilliseconds >= limitSeconds * 1_000
            ? localDayKey
            : nil
        return replacing(dailyLimitEnabled: enabled,
                         dailyLimitSeconds: limitSeconds,
                         limitReachedDayKey: reachedDay)
    }

    /// Starts a new logical day only when the supplied sequence moves forward.
    /// Equal or older sequences (including a timezone/date rollback) leave the
    /// day key, usage, warning marker, and limit state untouched.
    public func advance(to day: ServiceDailyLimitDay) -> ServiceDailyLimitState {
        guard day.daySequence > daySequence else { return self }
        return replacing(localDayKey: day.localDayKey,
                         daySequence: day.daySequence,
                         usedMilliseconds: 0,
                         limitReachedDayKey: nil,
                         warningShownDayKey: nil)
    }

    public static let fiveMinutesMilliseconds: Int64 = 5 * 60 * 1_000

    private func replacing(serviceID: String? = nil,
                           dailyLimitEnabled: Bool? = nil,
                           dailyLimitSeconds: Int64? = nil,
                           localDayKey: String? = nil,
                           daySequence: Int64? = nil,
                           usedMilliseconds: Int64? = nil,
                           limitReachedDayKey: String?? = nil,
                           warningShownDayKey: String?? = nil) -> ServiceDailyLimitState {
        ServiceDailyLimitState(
            serviceID: serviceID ?? self.serviceID,
            dailyLimitEnabled: dailyLimitEnabled ?? self.dailyLimitEnabled,
            dailyLimitSeconds: dailyLimitSeconds ?? self.dailyLimitSeconds,
            localDayKey: localDayKey ?? self.localDayKey,
            daySequence: daySequence ?? self.daySequence,
            usedMilliseconds: usedMilliseconds ?? self.usedMilliseconds,
            limitReachedDayKey: limitReachedDayKey ?? self.limitReachedDayKey,
            warningShownDayKey: warningShownDayKey ?? self.warningShownDayKey
        )
    }
}
