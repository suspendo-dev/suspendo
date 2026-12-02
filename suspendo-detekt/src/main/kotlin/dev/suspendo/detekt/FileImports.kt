package dev.suspendo.detekt

import org.jetbrains.kotlin.psi.KtFile

/**
 * Lightweight view of a Kotlin file's import directives used to resolve simple
 * type/function names and import aliases without requiring compiler type
 * resolution (design notes, D14 Tier-1 static analysis).
 */
internal class FileImports(
    private val exactImports: Map<String, String>,
    private val starImports: Set<String>,
) {
    /** Returns the imported FQN for [simpleName] (including import aliases), or `null`. */
    fun resolvedFqn(simpleName: String): String? = exactImports[simpleName]

    /**
     * Returns `true` when [simpleName] is explicitly imported from [packagePrefix]
     * or covered by a star import of [packagePrefix].
     */
    fun isImportedFrom(simpleName: String, packagePrefix: String): Boolean {
        val exact = exactImports[simpleName]
        return if (exact != null) {
            exact == "$packagePrefix.$simpleName" || exact.startsWith("$packagePrefix.")
        } else {
            packagePrefix in starImports
        }
    }

    /**
     * Returns `true` when [simpleName] is not explicitly imported from a package
     * outside [allowedPackages]. Allows bare or star-imported names while avoiding
     * false positives when a file imports an unrelated symbol with the same name.
     */
    fun isNotConflictingImport(simpleName: String, allowedPackages: Set<String>): Boolean {
        val exact = exactImports[simpleName] ?: return true
        return allowedPackages.any { pkg -> exact == "$pkg.$simpleName" || exact.startsWith("$pkg.") }
    }

    /** Returns `true` when any import in the file originates from [packagePrefix]. */
    fun hasPackageImport(packagePrefix: String): Boolean =
        packagePrefix in starImports || exactImports.values.any { it.startsWith("$packagePrefix.") }

    companion object {
        val EMPTY: FileImports = FileImports(emptyMap(), emptySet())

        fun from(file: KtFile): FileImports {
            val exact = mutableMapOf<String, String>()
            val stars = mutableSetOf<String>()
            for (directive in file.importDirectives) {
                val fqName = directive.importedFqName?.asString() ?: continue
                if (directive.isAllUnder) {
                    stars += fqName
                } else {
                    val localName = directive.aliasName ?: fqName.substringAfterLast('.')
                    exact[localName] = fqName
                }
            }
            return FileImports(exact, stars)
        }
    }
}
