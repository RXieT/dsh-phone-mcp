package io.github.ccch1mneyyy.dsh_app.mcp

import android.content.Context
import android.net.Uri
import android.system.Os
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.asn1.x500.style.IETFUtils
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.openssl.PEMEncryptedKeyPair
import org.bouncycastle.openssl.PEMKeyPair
import org.bouncycastle.openssl.PEMParser
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter
import org.bouncycastle.pkcs.PKCS8EncryptedPrivateKeyInfo
import org.conscrypt.Conscrypt
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.StringReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket

/**
 * Loads, validates, and builds SSLContext/SSLServerSocket from user-imported CA-signed
 * PEM or PKCS#12 certificate bundles stored in app-private filesDir/tls/.
 */
object McpTlsLoader {
    private const val TLS_DIR_NAME = "tls"
    private const val FILE_FULLCHAIN_PEM = "fullchain.pem"
    private const val FILE_PRIVKEY_PEM = "privkey.pem"
    private const val FILE_KEYSTORE_P12 = "keystore.p12"
    private const val MAX_TLS_FILE_BYTES = 512 * 1024

    data class ImportResult(
        val ok: Boolean,
        val fileName: String,
        val error: String? = null,
    )

    data class CertInfo(
        val valid: Boolean,
        val format: String,
        val subjectCn: String? = null,
        val sans: List<String> = emptyList(),
        val issuerCn: String? = null,
        val notBeforeMs: Long = 0L,
        val notAfterMs: Long = 0L,
        val chainLength: Int = 0,
        val expired: Boolean = false,
        val notYetValid: Boolean = false,
        val selfSigned: Boolean = false,
        val error: String? = null,
    )

    private data class TlsMaterial(
        val format: String,
        val privateKey: PrivateKey,
        val chain: List<X509Certificate>,
    )

    private fun tlsDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, TLS_DIR_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        runCatching {
            dir.setReadable(false, false)
            dir.setReadable(true, true)
            dir.setWritable(false, false)
            dir.setWritable(true, true)
            dir.setExecutable(false, false)
            dir.setExecutable(true, true)
            Os.chmod(dir.absolutePath, 448) // 0700
        }
        return dir
    }

    private fun pemCertFile(context: Context): File = File(tlsDir(context), FILE_FULLCHAIN_PEM)
    private fun pemKeyFile(context: Context): File = File(tlsDir(context), FILE_PRIVKEY_PEM)
    private fun p12File(context: Context): File = File(tlsDir(context), FILE_KEYSTORE_P12)

    fun hasPemCert(context: Context): Boolean = pemCertFile(context).let { it.isFile && it.length() > 0L }
    fun hasPemKey(context: Context): Boolean = pemKeyFile(context).let { it.isFile && it.length() > 0L }
    fun hasPkcs12(context: Context): Boolean = p12File(context).let { it.isFile && it.length() > 0L }

    fun importPemCert(context: Context, uri: Uri): ImportResult =
        importUriToFile(context, uri, pemCertFile(context), FILE_FULLCHAIN_PEM)

    fun importPemKey(context: Context, uri: Uri): ImportResult =
        importUriToFile(context, uri, pemKeyFile(context), FILE_PRIVKEY_PEM)

    fun importPkcs12(context: Context, uri: Uri): ImportResult =
        importUriToFile(context, uri, p12File(context), FILE_KEYSTORE_P12)

    fun clearAll(context: Context) {
        val dir = tlsDir(context)
        listOf(FILE_FULLCHAIN_PEM, FILE_PRIVKEY_PEM, FILE_KEYSTORE_P12).forEach { name ->
            runCatching { File(dir, name).delete() }
        }
    }

    private fun importUriToFile(context: Context, uri: Uri, target: File, displayName: String): ImportResult {
        return try {
            val bytes = context.applicationContext.contentResolver.openInputStream(uri)?.use { input ->
                readBoundedBytes(input, MAX_TLS_FILE_BYTES)
            } ?: return ImportResult(false, displayName, "Cannot open selected file")

            if (bytes.isEmpty()) {
                return ImportResult(false, displayName, "Selected file is empty")
            }

            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeBytes(bytes)
            applyOwnerOnlyPermissions(tmp)
            if (target.exists() && !target.delete()) {
                runCatching { tmp.delete() }
                return ImportResult(false, displayName, "Failed to replace $displayName")
            }
            if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
                runCatching { tmp.delete() }
            }
            applyOwnerOnlyPermissions(target)
            ImportResult(true, displayName)
        } catch (t: Throwable) {
            ImportResult(false, displayName, t.message ?: t.javaClass.simpleName)
        }
    }

    private fun readBoundedBytes(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > maxBytes) {
                throw IllegalArgumentException("File exceeds ${maxBytes / 1024} KB limit")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun applyOwnerOnlyPermissions(file: File) {
        runCatching {
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
            file.setExecutable(false, false)
            Os.chmod(file.absolutePath, 384) // 0600
        }
    }

    fun inspect(context: Context, config: McpConfig): CertInfo {
        val format = config.tlsFormat
        return try {
            val material = loadAndValidateMaterial(context, config)
            extractCertInfo(material, errorOverride = null)
        } catch (t: Throwable) {
            // Try to still show cert metadata (e.g. if expired or key missing/mismatch) when cert file is readable.
            val partial = runCatching {
                if (format == McpConfig.TLS_FORMAT_PEM && hasPemCert(context)) {
                    val chain = parsePemCertificates(pemCertFile(context).readBytes())
                    if (chain.isNotEmpty()) {
                        extractCertInfo(
                            TlsMaterial(format, DummyPrivateKey, chain),
                            errorOverride = t.message ?: t.javaClass.simpleName,
                        )
                    } else null
                } else null
            }.getOrNull()

            partial ?: CertInfo(
                valid = false,
                format = format,
                error = t.message ?: t.javaClass.simpleName,
            )
        }
    }

    fun createServerSocket(
        context: Context,
        config: McpConfig,
        addr: InetAddress,
        port: Int,
        backlog: Int,
    ): SSLServerSocket {
        val material = loadAndValidateMaterial(context, config)
        val info = extractCertInfo(material, errorOverride = null)
        if (info.expired) {
            throw IllegalStateException("TLS certificate has expired")
        }
        if (info.notYetValid) {
            throw IllegalStateException("TLS certificate is not valid yet")
        }

        val ephemeralPass = CharArray(24).also { chars ->
            val rnd = SecureRandom()
            val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
            for (i in chars.indices) chars[i] = alphabet[rnd.nextInt(alphabet.length)]
        }

        val keyStore = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("server", material.privateKey, ephemeralPass, material.chain.toTypedArray())
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, ephemeralPass)
        }
        ephemeralPass.fill('\u0000')

        val sslContext = runCatching {
            SSLContext.getInstance("TLS", Conscrypt.newProvider())
        }.getOrElse {
            SSLContext.getInstance("TLS")
        }
        sslContext.init(kmf.keyManagers, null, SecureRandom())

        val serverSocket = sslContext.serverSocketFactory.createServerSocket() as SSLServerSocket
        serverSocket.reuseAddress = true
        val allowedProtocols = serverSocket.supportedProtocols
            .filter { it == "TLSv1.3" || it == "TLSv1.2" }
            .toTypedArray()
        if (allowedProtocols.isEmpty()) {
            runCatching { serverSocket.close() }
            throw IllegalStateException("No TLSv1.2 or TLSv1.3 protocol supported by provider")
        }
        serverSocket.enabledProtocols = allowedProtocols
        serverSocket.bind(InetSocketAddress(addr, port), backlog)
        return serverSocket
    }

    private fun loadAndValidateMaterial(context: Context, config: McpConfig): TlsMaterial {
        val material = when (config.tlsFormat) {
            McpConfig.TLS_FORMAT_PKCS12 -> loadPkcs12Material(context, config.tlsP12Password)
            else -> loadPemMaterial(context)
        }
        val leaf = material.chain.firstOrNull()
            ?: throw IllegalStateException("Certificate chain is empty")
        verifyKeyMatchesCert(material.privateKey, leaf.publicKey)
        return material
    }

    private fun loadPemMaterial(context: Context): TlsMaterial {
        val certFile = pemCertFile(context)
        val keyFile = pemKeyFile(context)
        if (!certFile.isFile || certFile.length() == 0L) {
            throw IllegalStateException("Missing fullchain.pem")
        }
        if (!keyFile.isFile || keyFile.length() == 0L) {
            throw IllegalStateException("Missing privkey.pem")
        }
        val chain = parsePemCertificates(certFile.readBytes())
        if (chain.isEmpty()) {
            throw IllegalArgumentException("No X.509 certificate found in fullchain.pem")
        }
        val privateKey = parsePemPrivateKey(keyFile.readBytes())
        return TlsMaterial(McpConfig.TLS_FORMAT_PEM, privateKey, chain)
    }

    private fun loadPkcs12Material(context: Context, password: String): TlsMaterial {
        val file = p12File(context)
        if (!file.isFile || file.length() == 0L) {
            throw IllegalStateException("Missing PKCS#12 (.p12 / .pfx) file")
        }
        val raw = file.readBytes()
        val passChars = password.toCharArray()
        val ks = KeyStore.getInstance("PKCS12")
        try {
            ks.load(ByteArrayInputStream(raw), passChars)
        } catch (firstErr: Exception) {
            if (passChars.isEmpty()) {
                try {
                    ks.load(ByteArrayInputStream(raw), null)
                } catch (_: Exception) {
                    throw IllegalArgumentException("Failed to open PKCS#12 file (check password): ${firstErr.message}")
                }
            } else {
                throw IllegalArgumentException("Failed to open PKCS#12 file (check password): ${firstErr.message}")
            }
        }

        val aliases = ks.aliases()
        while (aliases.hasMoreElements()) {
            val alias = aliases.nextElement()
            if (!ks.isKeyEntry(alias)) continue
            val key = try {
                ks.getKey(alias, passChars)
            } catch (e: Exception) {
                if (passChars.isEmpty()) {
                    ks.getKey(alias, null)
                } else {
                    throw IllegalArgumentException("Wrong PKCS#12 key password: ${e.message}")
                }
            } as? PrivateKey ?: continue

            val certChain = ks.getCertificateChain(alias)
                ?.mapNotNull { it as? X509Certificate }
                ?.takeIf { it.isNotEmpty() }
                ?: (ks.getCertificate(alias) as? X509Certificate)?.let { listOf(it) }
                ?: continue

            return TlsMaterial(McpConfig.TLS_FORMAT_PKCS12, key, certChain)
        }
        throw IllegalArgumentException("No private key entry found in PKCS#12 keystore")
    }

    private fun parsePemCertificates(rawBytes: ByteArray): List<X509Certificate> {
        val pemText = decodePemText(rawBytes)
        val cf = CertificateFactory.getInstance("X.509")
        val result = ArrayList<X509Certificate>()
        PEMParser(StringReader(pemText)).use { parser ->
            while (true) {
                val obj = parser.readObject() ?: break
                if (obj is X509CertificateHolder) {
                    val cert = cf.generateCertificate(ByteArrayInputStream(obj.encoded)) as X509Certificate
                    result.add(cert)
                }
            }
        }
        return result
    }

    private fun parsePemPrivateKey(rawBytes: ByteArray): PrivateKey {
        val pemText = decodePemText(rawBytes)
        PEMParser(StringReader(pemText)).use { parser ->
            while (true) {
                val obj = parser.readObject() ?: break
                when (obj) {
                    is PEMKeyPair -> return convertPrivateKeyInfo(obj.privateKeyInfo)
                    is PrivateKeyInfo -> return convertPrivateKeyInfo(obj)
                    is PEMEncryptedKeyPair, is PKCS8EncryptedPrivateKeyInfo -> {
                        throw IllegalArgumentException(
                            "Encrypted PEM private keys are not supported; decrypt privkey.pem or use PKCS#12 (.p12)",
                        )
                    }
                }
            }
        }
        throw IllegalArgumentException("No supported PKCS#1 or PKCS#8 private key found in privkey.pem")
    }

    private fun convertPrivateKeyInfo(info: PrivateKeyInfo): PrivateKey {
        val primary = runCatching { JcaPEMKeyConverter().getPrivateKey(info) }.getOrNull()
        if (primary != null) return primary

        val encoded = info.encoded
        val spec = PKCS8EncodedKeySpec(encoded)
        val oidAlg = when (info.privateKeyAlgorithm.algorithm.id) {
            "1.2.840.113549.1.1.1" -> "RSA"
            "1.2.840.10045.2.1" -> "EC"
            "1.3.101.112" -> "Ed25519"
            "1.3.101.113" -> "Ed448"
            else -> "RSA"
        }
        val conscrypt = runCatching { Conscrypt.newProvider() }.getOrNull()
        if (conscrypt != null) {
            runCatching { return KeyFactory.getInstance(oidAlg, conscrypt).generatePrivate(spec) }
        }
        return KeyFactory.getInstance(oidAlg).generatePrivate(spec)
    }

    private fun decodePemText(rawBytes: ByteArray): String {
        val offset = if (rawBytes.size >= 3 &&
            rawBytes[0] == 0xEF.toByte() &&
            rawBytes[1] == 0xBB.toByte() &&
            rawBytes[2] == 0xBF.toByte()
        ) 3 else 0
        return String(rawBytes, offset, rawBytes.size - offset, Charsets.UTF_8)
    }

    private fun verifyKeyMatchesCert(privateKey: PrivateKey, publicKey: PublicKey) {
        val alg = when (privateKey.algorithm.uppercase()) {
            "RSA" -> "SHA256withRSA"
            "EC", "ECDSA" -> "SHA256withECDSA"
            "EDDSA", "ED25519" -> "Ed25519"
            "ED448" -> "Ed448"
            else -> "SHA256with${privateKey.algorithm}"
        }
        val challenge = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val ok = try {
            val signer = createSignature(alg)
            signer.initSign(privateKey)
            signer.update(challenge)
            val sig = signer.sign()

            val verifier = createSignature(alg)
            verifier.initVerify(publicKey)
            verifier.update(challenge)
            verifier.verify(sig)
        } catch (t: Throwable) {
            throw IllegalArgumentException("Private key does not match certificate (${t.message})")
        }
        if (!ok) {
            throw IllegalArgumentException("Private key does not match certificate public key")
        }
    }

    private fun createSignature(alg: String): Signature {
        val defaultSig = runCatching { Signature.getInstance(alg) }.getOrNull()
        if (defaultSig != null) return defaultSig
        return Signature.getInstance(alg, Conscrypt.newProvider())
    }

    private fun extractCertInfo(material: TlsMaterial, errorOverride: String?): CertInfo {
        val leaf = material.chain.first()
        val now = System.currentTimeMillis()
        val notBefore = leaf.notBefore.time
        val notAfter = leaf.notAfter.time
        val expired = now > notAfter
        val notYetValid = now < notBefore
        val subjectCn = extractCn(leaf.subjectX500Principal.encoded)
        val issuerCn = extractCn(leaf.issuerX500Principal.encoded)
        val sans = extractSans(leaf)
        val selfSigned = material.chain.size == 1 &&
            leaf.issuerX500Principal == leaf.subjectX500Principal &&
            runCatching { leaf.verify(leaf.publicKey); true }.getOrDefault(false)

        val err = errorOverride ?: when {
            expired -> "Certificate expired"
            notYetValid -> "Certificate not valid yet"
            else -> null
        }

        return CertInfo(
            valid = err == null,
            format = material.format,
            subjectCn = subjectCn,
            sans = sans,
            issuerCn = issuerCn,
            notBeforeMs = notBefore,
            notAfterMs = notAfter,
            chainLength = material.chain.size,
            expired = expired,
            notYetValid = notYetValid,
            selfSigned = selfSigned,
            error = err,
        )
    }

    private fun extractCn(encodedX500Principal: ByteArray): String? = runCatching {
        val x500 = X500Name.getInstance(encodedX500Principal)
        val rdns = x500.getRDNs(BCStyle.CN)
        rdns.firstOrNull()?.first?.value?.let { IETFUtils.valueToString(it) }?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun extractSans(cert: X509Certificate): List<String> = runCatching {
        val entries = cert.subjectAlternativeNames ?: return@runCatching emptyList()
        entries.mapNotNull { entry ->
            val type = entry.getOrNull(0) as? Int ?: return@mapNotNull null
            val value = entry.getOrNull(1)?.toString()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (type == 2 || type == 7) value else null
        }.distinct()
    }.getOrDefault(emptyList())

    private object DummyPrivateKey : PrivateKey {
        override fun getAlgorithm(): String = "NONE"
        override fun getFormat(): String? = null
        override fun getEncoded(): ByteArray? = null
    }
}
