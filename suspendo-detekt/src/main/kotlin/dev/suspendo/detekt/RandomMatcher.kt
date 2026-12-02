package dev.suspendo.detekt

internal object RandomMatcher {

    private val KOTLIN_RANDOM_METHODS = setOf(
        "nextInt",
        "nextLong",
        "nextDouble",
        "nextFloat",
        "nextBoolean",
        "nextBytes",
        "nextBits",
        "nextUInt",
        "nextULong",
        "nextUBytes",
    )

    fun matchRandom(info: CallInfo, imports: FileImports): CallMatch? =
        matchKotlinRandom(info, imports) ?: matchJvmRandom(info, imports)

    fun matchUuid(info: CallInfo, imports: FileImports): CallMatch? {
        val isQualified = info.calleeName == "randomUUID" && info.matchesReceiverType("UUID", "java.util", imports)
        val isStatic = info.matchesStaticImport("java.util.UUID", "randomUUID", imports)
        return if (isQualified || isStatic) {
            CallMatch("java.util.UUID.randomUUID", CallCategory.RANDOM, info.reportElement)
        } else {
            null
        }
    }

    private fun matchKotlinRandom(info: CallInfo, imports: FileImports): CallMatch? {
        val resolvedFqn = imports.resolvedFqn(info.calleeName)
        val methodName = resolvedFqn?.substringAfterLast('.') ?: info.calleeName
        if (methodName !in KOTLIN_RANDOM_METHODS) return null
        val matched = isKotlinRandomReceiver(info.receiverText, imports) ||
            isImportedKotlinRandom(info, imports)
        if (!matched) return null
        return CallMatch("kotlin.random.Random.$methodName", CallCategory.RANDOM, info.reportElement)
    }

    private fun isKotlinRandomReceiver(receiverText: String?, imports: FileImports): Boolean {
        val base = receiverText?.removeSuffix(".Default") ?: return false
        return base == "kotlin.random.Random" ||
            (base == "Random" && imports.isNotConflictingImport("Random", setOf("kotlin.random"))) ||
            imports.resolvedFqn(base) == "kotlin.random.Random"
    }

    private fun isImportedKotlinRandom(info: CallInfo, imports: FileImports): Boolean =
        info.receiverText == null &&
            (
                imports.isImportedFrom(info.calleeName, "kotlin.random") ||
                    imports.isImportedFrom(info.calleeName, "kotlin.random.Random.Default")
                )

    private fun matchJvmRandom(info: CallInfo, imports: FileImports): CallMatch? {
        val callId = when {
            info.argCount == 0 && info.matchesTypeConstructor("Random", "java.util", imports) -> "java.util.Random"
            info.matchesTypeConstructor("SecureRandom", "java.security", imports) -> "java.security.SecureRandom"
            matchesThreadLocalRandom(info, imports) -> "java.util.concurrent.ThreadLocalRandom.current"
            matchesMathRandom(info, imports) -> "java.lang.Math.random"
            else -> null
        }
        return callId?.let { CallMatch(it, CallCategory.RANDOM, info.reportElement) }
    }

    private fun matchesThreadLocalRandom(info: CallInfo, imports: FileImports): Boolean =
        info.calleeName == "current" && info.matchesReceiverType("ThreadLocalRandom", "java.util.concurrent", imports)

    private fun matchesMathRandom(info: CallInfo, imports: FileImports): Boolean =
        (info.calleeName == "random" && info.matchesReceiverType("Math", "java.lang", imports)) ||
            info.matchesStaticImport("java.lang.Math", "random", imports)
}
