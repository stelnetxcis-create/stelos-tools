package dev.ii.tools.link.relay

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Self-signed ECDSA P-256 TLS identity for the Android relay server, stored in app-private
 * files (`relay_identity/cert.der` and `key.der`). Generated once on first use and never
 * silently regenerated if the stored files become unreadable.
 */
internal class RelayIdentity(
    val certificate: X509Certificate,
    val privateKey: PrivateKey,
    val fingerprint: String,
) {
    fun createSslContext(): SSLContext {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType())
        ks.load(null, null)
        ks.setKeyEntry("relay", privateKey, CharArray(0), arrayOf(certificate))
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, CharArray(0))
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
    }

    companion object {
        private const val DIR = "relay_identity"
        private const val CERT_FILE = "cert.der"
        private const val KEY_FILE = "key.der"

        fun loadOrCreate(ctx: Context): RelayIdentity {
            val dir = File(ctx.filesDir, DIR)
            val certFile = File(dir, CERT_FILE)
            val keyFile = File(dir, KEY_FILE)
            if (certFile.exists() || keyFile.exists()) {
                require(certFile.exists() && keyFile.exists()) { "Incomplete relay identity files" }
                val certBytes = certFile.readBytes()
                val keyBytes = keyFile.readBytes()
                val cert = CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
                val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(keyBytes))
                return RelayIdentity(cert, key, sha256Hex(cert.encoded))
            }
            val created = generate()
            dir.mkdirs()
            val certTmp = File(dir, "$CERT_FILE.tmp")
            val keyTmp = File(dir, "$KEY_FILE.tmp")
            certTmp.writeBytes(created.certificate.encoded)
            keyTmp.writeBytes(created.privateKey.encoded)
            certTmp.setReadable(false, false)
            certTmp.setReadable(true, true)
            keyTmp.setReadable(false, false)
            keyTmp.setReadable(true, true)
            certTmp.renameTo(certFile)
            keyTmp.renameTo(keyFile)
            return created
        }

        internal fun generate(): RelayIdentity {
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
            val kp = kpg.generateKeyPair()
            val certBytes = buildSelfSignedCert(kp.public.encoded, kp.private)
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
            return RelayIdentity(cert, kp.private, sha256Hex(cert.encoded))
        }

        internal fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        // ── Minimal ASN.1 DER X.509 v3 builder (ECDSA P-256 + SHA256withECDSA) ──

        private val OID_ECDSA_SHA256 = intArrayOf(1, 2, 840, 10045, 4, 3, 2)
        private val OID_COMMON_NAME = intArrayOf(2, 5, 4, 3)

        private fun buildSelfSignedCert(subjectPublicKeyInfoDer: ByteArray, privateKey: PrivateKey): ByteArray {
            val serial = BigInteger(128, SecureRandom()).abs().max(BigInteger.ONE)
            val now = System.currentTimeMillis()
            val notBefore = Date(now - 86_400_000L) // -1 day for clock skew
            val notAfter = Date(now + 10L * 365 * 86_400_000L) // +10 years

            val algId = derSequence(derOid(OID_ECDSA_SHA256))
            val dn = derSequence(
                derSet(
                    derSequence(
                        derOid(OID_COMMON_NAME),
                        derUtf8("ii-relay"),
                    ),
                ),
            )
            val validity = derSequence(derTime(notBefore), derTime(notAfter))
            val version = derExplicit(0, derInteger(BigInteger.valueOf(2))) // v3

            val tbs = derSequence(
                version,
                derInteger(serial),
                algId,
                dn,
                validity,
                dn,
                subjectPublicKeyInfoDer,
            )

            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initSign(privateKey)
            sig.update(tbs)
            val sigBytes = sig.sign()

            return derSequence(
                tbs,
                algId,
                derBitString(sigBytes),
            )
        }

        private fun derTag(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(content.size + 6)
            out.write(tag)
            val len = content.size
            when {
                len < 128 -> out.write(len)
                len < 256 -> {
                    out.write(0x81)
                    out.write(len)
                }
                len < 65536 -> {
                    out.write(0x82)
                    out.write(len shr 8)
                    out.write(len and 0xff)
                }
                else -> {
                    out.write(0x83)
                    out.write((len shr 16) and 0xff)
                    out.write((len shr 8) and 0xff)
                    out.write(len and 0xff)
                }
            }
            out.write(content)
            return out.toByteArray()
        }

        private fun derSequence(vararg items: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            items.forEach { out.write(it) }
            return derTag(0x30, out.toByteArray())
        }

        private fun derSet(vararg items: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            items.forEach { out.write(it) }
            return derTag(0x31, out.toByteArray())
        }

        private fun derExplicit(tagNum: Int, item: ByteArray): ByteArray =
            derTag(0xA0 or tagNum, item)

        private fun derInteger(value: BigInteger): ByteArray =
            derTag(0x02, value.toByteArray())

        private fun derBitString(bytes: ByteArray): ByteArray {
            val out = ByteArray(bytes.size + 1)
            out[0] = 0
            System.arraycopy(bytes, 0, out, 1, bytes.size)
            return derTag(0x03, out)
        }

        private fun derUtf8(s: String): ByteArray = derTag(0x0C, s.toByteArray(Charsets.UTF_8))

        private fun derOid(arcs: IntArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(arcs[0] * 40 + arcs[1])
            for (i in 2 until arcs.size) {
                var v = arcs[i]
                val tmp = ByteArray(5)
                var n = 0
                tmp[n++] = (v and 0x7f).toByte()
                v = v ushr 7
                while (v > 0) {
                    tmp[n++] = ((v and 0x7f) or 0x80).toByte()
                    v = v ushr 7
                }
                for (j in n - 1 downTo 0) out.write(tmp[j].toInt())
            }
            return derTag(0x06, out.toByteArray())
        }

        private fun derTime(date: Date): ByteArray {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            return derTag(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
        }
    }
}
