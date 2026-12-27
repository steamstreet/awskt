@file:OptIn(ExperimentalForeignApi::class, InternalAPI::class)

package com.steamstreet.awskt.http

import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.locks.SynchronizedObject
import io.ktor.utils.io.locks.synchronized
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.io.IOException
import platform.posix.F_OK
import platform.posix.RTLD_LOCAL
import platform.posix.RTLD_NOW
import platform.posix.SIGPIPE
import platform.posix.SIG_DFL
import platform.posix.SIG_IGN
import platform.posix.access
import platform.posix.dlerror
import platform.posix.dlopen
import platform.posix.dlsym
import platform.posix.errno
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.signal
import kotlin.io.encoding.Base64

private typealias Ptr = COpaquePointer?
private typealias Fn<T> = CPointer<CFunction<T>>

/**
 * The parts of OpenSSL 3 the engine uses, loaded from the system the first time they are needed.
 * The names are OpenSSL's own, so its manual pages describe them.
 */
@Suppress("PropertyName", "LocalVariableName")
internal class OpenSsl private constructor(ssl: COpaquePointer, crypto: COpaquePointer) {
    val TLS_client_method: Fn<() -> Ptr> = ssl.symbol("TLS_client_method")
    val SSL_CTX_new: Fn<(Ptr) -> Ptr> = ssl.symbol("SSL_CTX_new")
    val SSL_CTX_ctrl: Fn<(Ptr, Int, Long, Ptr) -> Long> = ssl.symbol("SSL_CTX_ctrl")
    val SSL_CTX_set_verify: Fn<(Ptr, Int, Ptr) -> Unit> = ssl.symbol("SSL_CTX_set_verify")
    val SSL_CTX_get_cert_store: Fn<(Ptr) -> Ptr> = ssl.symbol("SSL_CTX_get_cert_store")
    val SSL_CTX_load_verify_locations: Fn<(Ptr, CPointer<ByteVar>?, CPointer<ByteVar>?) -> Int> =
        ssl.symbol("SSL_CTX_load_verify_locations")
    val SSL_new: Fn<(Ptr) -> Ptr> = ssl.symbol("SSL_new")
    val SSL_free: Fn<(Ptr) -> Unit> = ssl.symbol("SSL_free")
    val SSL_set_fd: Fn<(Ptr, Int) -> Int> = ssl.symbol("SSL_set_fd")
    val SSL_ctrl: Fn<(Ptr, Int, Long, Ptr) -> Long> = ssl.symbol("SSL_ctrl")
    val SSL_set1_host: Fn<(Ptr, CPointer<ByteVar>?) -> Int> = ssl.symbol("SSL_set1_host")
    val SSL_get0_param: Fn<(Ptr) -> Ptr> = ssl.symbol("SSL_get0_param")
    val SSL_connect: Fn<(Ptr) -> Int> = ssl.symbol("SSL_connect")
    val SSL_read: Fn<(Ptr, Ptr, Int) -> Int> = ssl.symbol("SSL_read")
    val SSL_peek: Fn<(Ptr, Ptr, Int) -> Int> = ssl.symbol("SSL_peek")
    val SSL_write: Fn<(Ptr, Ptr, Int) -> Int> = ssl.symbol("SSL_write")
    val SSL_shutdown: Fn<(Ptr) -> Int> = ssl.symbol("SSL_shutdown")
    val SSL_get_error: Fn<(Ptr, Int) -> Int> = ssl.symbol("SSL_get_error")
    val SSL_get_verify_result: Fn<(Ptr) -> Long> = ssl.symbol("SSL_get_verify_result")

    val ERR_clear_error: Fn<() -> Unit> = crypto.symbol("ERR_clear_error")
    val ERR_get_error: Fn<() -> ULong> = crypto.symbol("ERR_get_error")
    val ERR_error_string_n: Fn<(ULong, CPointer<ByteVar>?, ULong) -> Unit> = crypto.symbol("ERR_error_string_n")
    val X509_verify_cert_error_string: Fn<(Long) -> CPointer<ByteVar>?> =
        crypto.symbol("X509_verify_cert_error_string")
    val X509_VERIFY_PARAM_set1_ip_asc: Fn<(Ptr, CPointer<ByteVar>?) -> Int> =
        crypto.symbol("X509_VERIFY_PARAM_set1_ip_asc")
    val X509_LOOKUP_meth_new: Fn<(CPointer<ByteVar>?) -> Ptr> = crypto.symbol("X509_LOOKUP_meth_new")
    val X509_LOOKUP_meth_set_get_by_subject: Fn<(Ptr, Ptr) -> Int> =
        crypto.symbol("X509_LOOKUP_meth_set_get_by_subject")
    val X509_STORE_add_lookup: Fn<(Ptr, Ptr) -> Ptr> = crypto.symbol("X509_STORE_add_lookup")
    val X509_LOOKUP_set_method_data: Fn<(Ptr, Ptr) -> Int> = crypto.symbol("X509_LOOKUP_set_method_data")
    val X509_LOOKUP_get_method_data: Fn<(Ptr) -> Ptr> = crypto.symbol("X509_LOOKUP_get_method_data")
    val X509_LOOKUP_get_store: Fn<(Ptr) -> Ptr> = crypto.symbol("X509_LOOKUP_get_store")
    val X509_STORE_add_cert: Fn<(Ptr, Ptr) -> Int> = crypto.symbol("X509_STORE_add_cert")
    val X509_OBJECT_set1_X509: Fn<(Ptr, Ptr) -> Int> = crypto.symbol("X509_OBJECT_set1_X509")
    val X509_get_subject_name: Fn<(Ptr) -> Ptr> = crypto.symbol("X509_get_subject_name")
    val X509_NAME_cmp: Fn<(Ptr, Ptr) -> Int> = crypto.symbol("X509_NAME_cmp")
    val i2d_X509_NAME: Fn<(Ptr, CPointer<CPointerVar<UByteVar>>?) -> Int> = crypto.symbol("i2d_X509_NAME")
    val d2i_X509: Fn<(CPointer<COpaquePointerVar>?, CPointer<CPointerVar<UByteVar>>?, Long) -> Ptr> =
        crypto.symbol("d2i_X509")
    val X509_free: Fn<(Ptr) -> Unit> = crypto.symbol("X509_free")

    /** The oldest entry of this thread's OpenSSL error queue, as text. */
    fun lastError(): String = memScoped {
        val code = ERR_get_error()
        if (code == 0uL) return "no further detail"
        val text = allocArray<ByteVar>(256)
        ERR_error_string_n(code, text, 256uL)
        text.toKString()
    }

    companion object {
        /** Throws [TlsHandshakeException] every time it is read if the system has no OpenSSL 3. */
        val instance: OpenSsl by lazy {
            // Writing to a connection the server has closed raises SIGPIPE, which by default ends the
            // process. OpenSSL offers no way to write without it. A handler the application installed
            // is left alone.
            val previous = signal(SIGPIPE, SIG_IGN)
            if (previous != SIG_DFL && previous != SIG_IGN) signal(SIGPIPE, previous)

            OpenSsl(ssl = open("libssl.so.3"), crypto = open("libcrypto.so.3"))
        }

        // RTLD_DEEPBIND makes the library look up its own symbols before the executable's. An
        // executable that also has an OpenSSL linked into it, as `jwt` does, exports that copy's
        // symbols, and libssl would otherwise call into a libcrypto it was not built with.
        private fun open(name: String): COpaquePointer =
            dlopen(name, RTLD_NOW or RTLD_LOCAL or RTLD_DEEPBIND) ?: throw TlsHandshakeException(
                "https needs OpenSSL 3, and $name could not be loaded: ${dlerror()?.toKString()}"
            )

        private const val RTLD_DEEPBIND = 8

        private fun <T : Function<*>> COpaquePointer.symbol(name: String): Fn<T> =
            dlsym(this, name)?.reinterpret()
                ?: throw TlsHandshakeException("The system's OpenSSL does not have $name")
    }
}

/**
 * An `SSL_CTX` that verifies servers against one file of root certificates. Contexts are kept for the
 * life of the process, one for each file.
 */
internal class TlsContext private constructor(private val caFile: String) {
    val api: OpenSsl = OpenSsl.instance

    private val lock = SynchronizedObject()
    private var allRootsLoaded = false

    val pointer: COpaquePointer = api.SSL_CTX_new(api.TLS_client_method())
        ?: throw TlsHandshakeException("SSL_CTX_new failed: ${api.lastError()}")

    init {
        api.SSL_CTX_ctrl(pointer, SSL_CTRL_SET_MIN_PROTO_VERSION, TLS1_2_VERSION, null)
        api.SSL_CTX_ctrl(pointer, SSL_CTRL_MODE, SSL_MODE_PARTIAL_WRITE or SSL_MODE_MOVING_BUFFER, null)
        api.SSL_CTX_set_verify(pointer, SSL_VERIFY_PEER, null)
        installRootLookup()
    }

    /**
     * Has OpenSSL ask [RootCertificates] for each root it needs, instead of loading the whole file.
     * Parsing the 140 or so certificates in the system's bundle takes longer than the rest of the
     * first request.
     */
    private fun installRootLookup() {
        val method = memScoped { api.X509_LOOKUP_meth_new("awskt roots".cstr.ptr) }
        api.X509_LOOKUP_meth_set_get_by_subject(method, staticCFunction(::findRoot).reinterpret())
        val lookup = api.X509_STORE_add_lookup(api.SSL_CTX_get_cert_store(pointer), method)
            ?: throw TlsHandshakeException("X509_STORE_add_lookup failed: ${api.lastError()}")
        // Neither this nor the method is ever freed, because the context is not.
        api.X509_LOOKUP_set_method_data(lookup, StableRef.create(RootCertificates(api, caFile)).asCPointer())
    }

    /**
     * Loads every root the ordinary way, and returns whether that is worth another attempt. The
     * lookup compares names byte for byte, and OpenSSL's own rules are looser, so a certificate the
     * lookup misses is not necessarily untrusted.
     */
    fun loadAllRoots(): Boolean = synchronized(lock) {
        if (allRootsLoaded) return false
        allRootsLoaded = true
        memScoped { api.SSL_CTX_load_verify_locations(pointer, caFile.cstr.ptr, null) } == 1
    }

    companion object {
        private val contextsLock = SynchronizedObject()
        private val contexts = HashMap<String, TlsContext>()

        fun forFile(caInfo: String?): TlsContext {
            val file = caInfo ?: defaultCaFile()
            return synchronized(contextsLock) { contexts.getOrPut(file) { TlsContext(file) } }
        }

        private fun defaultCaFile(): String =
            environment("SSL_CERT_FILE")
                ?: CA_FILES.firstOrNull { access(it, F_OK) == 0 }
                ?: throw TlsHandshakeException("No root certificates found. Looked in $CA_FILES. Set caInfo.")

        private val CA_FILES = listOf(
            "/etc/pki/tls/certs/ca-bundle.crt", // Amazon Linux, Fedora
            "/etc/ssl/certs/ca-certificates.crt", // Debian, Ubuntu, Alpine
            "/etc/ssl/ca-bundle.pem", // openSUSE
            "/etc/ssl/cert.pem",
        )

        // From openssl/ssl.h and openssl/tls1.h.
        private const val SSL_VERIFY_PEER = 1
        private const val SSL_CTRL_MODE = 33
        private const val SSL_CTRL_SET_MIN_PROTO_VERSION = 123
        private const val TLS1_2_VERSION = 0x0303L
        private const val SSL_MODE_PARTIAL_WRITE = 1L
        private const val SSL_MODE_MOVING_BUFFER = 2L
    }
}

/** The certificates in a PEM file, decoded from base64 but not parsed. */
internal class RootCertificates(private val api: OpenSsl, private val file: String) {
    private val certificates: List<ByteArray> by lazy { readPemCertificates(readFile(file)) }

    /** Adds every root with this subject to [store], and sets [result] to one of them. */
    fun find(store: Ptr, subject: Ptr, result: Ptr): Boolean {
        val name = encodedName(subject) ?: return false
        var found = false
        for (certificate in certificates) {
            // The name can also turn up as an issuer, so the parsed subject is what decides.
            if (!certificate.containsBytes(name)) continue
            val parsed = parse(certificate) ?: continue
            if (api.X509_NAME_cmp(api.X509_get_subject_name(parsed), subject) == 0) {
                api.X509_STORE_add_cert(store, parsed)
                if (!found) found = api.X509_OBJECT_set1_X509(result, parsed) == 1
            }
            api.X509_free(parsed)
        }
        return found
    }

    private fun encodedName(name: Ptr): ByteArray? = memScoped {
        val length = api.i2d_X509_NAME(name, null)
        if (length <= 0) return null
        val bytes = allocArray<UByteVar>(length)
        // i2d advances the pointer it is given past what it wrote.
        val cursor = alloc<CPointerVar<UByteVar>>().apply { value = bytes }
        api.i2d_X509_NAME(name, cursor.ptr)
        bytes.readBytes(length)
    }

    private fun parse(certificate: ByteArray): Ptr = memScoped {
        certificate.usePinned { pinned ->
            val cursor = alloc<CPointerVar<UByteVar>>().apply { value = pinned.addressOf(0).reinterpret() }
            api.d2i_X509(null, cursor.ptr, certificate.size.toLong())
        }
    }
}

/** `X509_LOOKUP_get_by_subject_fn`. An exception must not unwind into OpenSSL. */
private fun findRoot(lookup: Ptr, type: Int, name: Ptr, result: Ptr): Int = try {
    val api = OpenSsl.instance
    val roots = api.X509_LOOKUP_get_method_data(lookup)!!.asStableRef<RootCertificates>().get()
    if (type == X509_LU_X509 && roots.find(api.X509_LOOKUP_get_store(lookup), name, result)) 1 else 0
} catch (_: Throwable) {
    0
}

private const val X509_LU_X509 = 1

internal fun readPemCertificates(pem: String): List<ByteArray> {
    val certificates = ArrayList<ByteArray>()
    var position = 0
    while (true) {
        val begin = pem.indexOf(PEM_BEGIN, position)
        if (begin < 0) return certificates
        val end = pem.indexOf(PEM_END, begin)
        if (end < 0) return certificates
        // One damaged entry must not make the rest unusable.
        runCatching { Base64.Mime.decode(pem, begin + PEM_BEGIN.length, end) }.onSuccess { certificates.add(it) }
        position = end + PEM_END.length
    }
}

private const val PEM_BEGIN = "-----BEGIN CERTIFICATE-----"
private const val PEM_END = "-----END CERTIFICATE-----"

internal fun ByteArray.containsBytes(wanted: ByteArray): Boolean {
    if (wanted.isEmpty()) return true
    for (start in 0..size - wanted.size) {
        if (this[start] != wanted[0]) continue
        var matched = 1
        while (matched < wanted.size && this[start + matched] == wanted[matched]) matched++
        if (matched == wanted.size) return true
    }
    return false
}

private fun readFile(path: String): String {
    val file = fopen(path, "re") ?: throw IOException("Could not open $path: ${errorText(errno)}")
    try {
        val content = StringBuilder()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = buffer.usePinned { fread(it.addressOf(0), 1u, buffer.size.convert(), file) }.toInt()
            if (count <= 0) return content.toString()
            content.append(buffer.decodeToString(0, count))
        }
    } finally {
        fclose(file)
    }
}
