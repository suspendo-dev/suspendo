package dev.suspendo.detekt

internal object TimeMatcher {

    private val SYSTEM_CLOCK_METHODS = setOf("currentTimeMillis", "nanoTime")

    private val JAVA_TIME_NOW_TYPES = setOf(
        "Instant",
        "LocalDateTime",
        "LocalDate",
        "LocalTime",
        "ZonedDateTime",
        "OffsetDateTime",
        "OffsetTime",
    )

    private val JAVA_TIME_CLOCK_SYSTEM_METHODS = setOf("system", "systemUTC", "systemDefaultZone")

    private val CLOCK_SYSTEM_RECEIVERS = setOf(
        "Clock.System",
        "kotlinx.datetime.Clock.System",
        "kotlin.time.Clock.System",
    )

    fun matchSystemClock(info: CallInfo, imports: FileImports): CallMatch? {
        val matched = SYSTEM_CLOCK_METHODS.firstOrNull { method ->
            (info.calleeName == method && info.matchesReceiverType("System", "java.lang", imports)) ||
                info.matchesStaticImport("java.lang.System", method, imports)
        }
        return matched?.let { CallMatch("java.lang.System.$it", CallCategory.TIME, info.reportElement) }
    }

    fun matchJavaTime(info: CallInfo, imports: FileImports): CallMatch? =
        matchJavaTimeNow(info, imports) ?: matchJavaTimeClock(info, imports)

    fun matchDate(info: CallInfo, imports: FileImports): CallMatch? {
        val isDateCtor = info.argCount == 0 && info.matchesTypeConstructor("Date", "java.util", imports)
        return if (isDateCtor) CallMatch("java.util.Date", CallCategory.TIME, info.reportElement) else null
    }

    fun matchDelay(info: CallInfo, imports: FileImports): CallMatch? {
        val isUnqualified = info.matchesUnqualifiedCall("kotlinx.coroutines.delay", "delay", imports)
        val isQualified = info.receiverText == "kotlinx.coroutines" && info.calleeName == "delay"
        return if (isUnqualified || isQualified) {
            CallMatch("kotlinx.coroutines.delay", CallCategory.DELAY, info.reportElement)
        } else {
            null
        }
    }

    private fun matchJavaTimeNow(info: CallInfo, imports: FileImports): CallMatch? {
        val matchedType = JAVA_TIME_NOW_TYPES.firstOrNull { type ->
            (info.calleeName == "now" && info.matchesReceiverType(type, "java.time", imports)) ||
                info.matchesStaticImport("java.time.$type", "now", imports)
        }
        return matchedType?.let { CallMatch("java.time.$it.now", CallCategory.TIME, info.reportElement) }
    }

    private fun matchJavaTimeClock(info: CallInfo, imports: FileImports): CallMatch? {
        if (info.calleeName == "now" && info.receiverText in CLOCK_SYSTEM_RECEIVERS) {
            return CallMatch("Clock.System.now", CallCategory.TIME, info.reportElement)
        }
        val matchedMethod = JAVA_TIME_CLOCK_SYSTEM_METHODS.firstOrNull { method ->
            (info.calleeName == method && info.matchesReceiverType("Clock", "java.time", imports)) ||
                info.matchesStaticImport("java.time.Clock", method, imports)
        }
        return matchedMethod?.let { CallMatch("java.time.Clock.$it", CallCategory.TIME, info.reportElement) }
    }
}
