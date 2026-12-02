package dev.suspendo.detekt

import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtQualifiedExpression

internal object IoAndNetworkMatcher {

    private val NET_SOCKET_TYPES = setOf("Socket", "ServerSocket", "DatagramSocket")
    private val NET_CHANNEL_TYPES = setOf("SocketChannel", "ServerSocketChannel", "DatagramChannel")
    private val INET_METHODS = setOf("getByName", "getAllByName", "getLocalHost")
    private val URL_STREAM_METHODS = setOf("openStream", "openConnection")
    private val URL_READ_METHODS = setOf("readText", "readBytes")
    private val HTTP_SEND_METHODS = setOf("send", "sendAsync")

    private val NIO_FILE_CHANNEL_TYPES = setOf("FileChannel", "AsynchronousFileChannel")
    private val IO_STREAM_CONSTRUCTORS = setOf(
        "FileInputStream",
        "FileOutputStream",
        "FileReader",
        "FileWriter",
        "RandomAccessFile",
    )

    private val NIO_FILES_METHODS = setOf(
        "readString",
        "readAllBytes",
        "readAllLines",
        "lines",
        "newBufferedReader",
        "newInputStream",
        "readAttributes",
        "list",
        "walk",
        "find",
        "exists",
        "notExists",
        "isRegularFile",
        "isDirectory",
        "size",
        "write",
        "writeString",
        "newBufferedWriter",
        "newOutputStream",
        "createFile",
        "createTempFile",
        "createDirectory",
        "createDirectories",
        "delete",
        "deleteIfExists",
        "copy",
        "move",
    )

    private val RECEIVER_FILE_IO_METHODS = setOf(
        "readText",
        "readBytes",
        "readLines",
        "forEachLine",
        "useLines",
        "inputStream",
        "bufferedReader",
        "reader",
        "writeText",
        "writeBytes",
        "appendText",
        "appendBytes",
        "outputStream",
        "bufferedWriter",
        "listFiles",
    )

    fun matchNetworkIo(info: CallInfo, imports: FileImports): CallMatch? =
        matchSocketAndDns(info, imports) ?: matchUrlAndHttp(info, imports)

    fun matchFileIo(info: CallInfo, imports: FileImports): CallMatch? =
        matchNioFilesAndChannels(info, imports)
            ?: matchStreamConstructors(info, imports)
            ?: matchReceiverFileIo(info, imports)

    private fun matchSocketAndDns(info: CallInfo, imports: FileImports): CallMatch? {
        val socketType = NET_SOCKET_TYPES.firstOrNull { info.matchesTypeConstructor(it, "java.net", imports) }
        val channelType = if (info.calleeName == "open") {
            NET_CHANNEL_TYPES.firstOrNull { info.matchesReceiverType(it, "java.nio.channels", imports) }
        } else {
            null
        }
        val isInet = info.calleeName in INET_METHODS && info.matchesReceiverType("InetAddress", "java.net", imports)
        val callId = when {
            socketType != null -> "java.net.$socketType"
            channelType != null -> "java.nio.channels.$channelType.open"
            isInet -> "java.net.InetAddress.${info.calleeName}"
            else -> null
        }
        return callId?.let { CallMatch(it, CallCategory.NETWORK_IO, info.reportElement) }
    }

    private fun matchUrlAndHttp(info: CallInfo, imports: FileImports): CallMatch? {
        val receiverText = info.receiverText ?: return null
        val isUrlCall = isUrlReceiver(info)
        val callId = when {
            info.calleeName in URL_STREAM_METHODS -> "java.net.URL.${info.calleeName}"
            info.calleeName in URL_READ_METHODS && isUrlCall -> "java.net.URL.${info.calleeName}"
            info.calleeName in HTTP_SEND_METHODS && isHttpClientReceiver(receiverText, info.argCount, imports) ->
                "java.net.http.HttpClient.${info.calleeName}"
            else -> null
        }
        return callId?.let { CallMatch(it, CallCategory.NETWORK_IO, info.reportElement) }
    }

    private fun isUrlReceiver(info: CallInfo): Boolean {
        val receiver = info.receiverExpression ?: return false
        val callName = when (receiver) {
            is KtCallExpression -> (receiver.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()
            is KtQualifiedExpression ->
                ((receiver.selectorExpression as? KtCallExpression)?.calleeExpression as? KtNameReferenceExpression)
                    ?.getReferencedName()
            else -> null
        }
        return callName == "URL" || callName == "toURL"
    }

    private fun isHttpClientReceiver(receiverText: String, argCount: Int, imports: FileImports): Boolean =
        receiverText.contains("HttpClient") ||
            receiverText.contains("httpClient", ignoreCase = true) ||
            (imports.hasPackageImport("java.net.http") && argCount in 2..3)

    private fun matchNioFilesAndChannels(info: CallInfo, imports: FileImports): CallMatch? {
        val filesMethod = NIO_FILES_METHODS.firstOrNull { method ->
            (info.calleeName == method && info.matchesReceiverType("Files", "java.nio.file", imports)) ||
                info.matchesStaticImport("java.nio.file.Files", method, imports)
        }
        val channelType = if (info.calleeName == "open") {
            NIO_FILE_CHANNEL_TYPES.firstOrNull { info.matchesReceiverType(it, "java.nio.channels", imports) }
        } else {
            null
        }
        val callId = when {
            filesMethod != null -> "java.nio.file.Files.$filesMethod"
            channelType != null -> "java.nio.channels.$channelType.open"
            else -> null
        }
        return callId?.let { CallMatch(it, CallCategory.FILE_IO, info.reportElement) }
    }

    private fun matchStreamConstructors(info: CallInfo, imports: FileImports): CallMatch? {
        val streamType = IO_STREAM_CONSTRUCTORS.firstOrNull { info.matchesTypeConstructor(it, "java.io", imports) }
        return streamType?.let { CallMatch("java.io.$it", CallCategory.FILE_IO, info.reportElement) }
    }

    private val FILE_RECEIVER_PREFIXES = listOf("File(", "java.io.File(")
    private val PATH_RECEIVER_PREFIXES = listOf(
        "Path(",
        "Path.of(",
        "Paths.get(",
        "java.nio.file.Path.of(",
        "java.nio.file.Paths.get(",
    )

    private fun matchReceiverFileIo(info: CallInfo, imports: FileImports): CallMatch? {
        if (info.receiverExpression == null || info.calleeName !in RECEIVER_FILE_IO_METHODS) return null
        val owner = resolveFileIoOwner(info.receiverText.orEmpty(), info.calleeName, imports) ?: return null
        return CallMatch("$owner.${info.calleeName}", CallCategory.FILE_IO, info.reportElement)
    }

    private fun resolveFileIoOwner(receiverText: String, calleeName: String, imports: FileImports): String? =
        when {
            FILE_RECEIVER_PREFIXES.any(receiverText::startsWith) -> "java.io.File"
            PATH_RECEIVER_PREFIXES.any(receiverText::startsWith) -> "java.nio.file.Path"
            imports.isImportedFrom(calleeName, "kotlin.io.path") -> "kotlin.io.path"
            imports.hasPackageImport("java.io") -> "java.io.File"
            imports.hasPackageImport("java.nio.file") || imports.hasPackageImport("kotlin.io.path") -> "java.nio.file.Path"
            else -> null
        }
}
