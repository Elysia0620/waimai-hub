package com.waimaihub.app.privileged

import android.content.Context
import org.conscrypt.Conscrypt
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Security
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 纯本地持久化 RSA-2048 密钥与自签名 X.509 证书生成器（无额外重依赖，适配 Conscrypt TLSv1.3 无线调试）。
 */
object AdbKeyStoreHelper {
    private const val KEY_FILE = "waimaihub_adb_rsa.pk8"
    private const val CERT_FILE = "waimaihub_adb_cert.der"

    @Volatile
    private var conscryptInstalled = false

    fun ensureConscrypt() {
        if (conscryptInstalled) return
        synchronized(this) {
            if (conscryptInstalled) return
            runCatching {
                if (Security.getProvider("Conscrypt") == null) {
                    Security.insertProviderAt(Conscrypt.newProvider(), 1)
                }
            }
            conscryptInstalled = true
        }
    }

    fun hasSavedIdentity(context: Context): Boolean {
        val dir = context.noBackupFilesDir
        return File(dir, KEY_FILE).exists() && File(dir, CERT_FILE).exists()
    }

    fun loadOrCreate(context: Context): Pair<PrivateKey, Certificate> {
        ensureConscrypt()
        val dir = context.noBackupFilesDir
        val keyFile = File(dir, KEY_FILE)
        val certFile = File(dir, CERT_FILE)

        if (keyFile.exists() && certFile.exists()) {
            val loaded = runCatching {
                val pk = KeyFactory.getInstance("RSA")
                    .generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                val cert = CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(certFile.readBytes()))
                pk to cert
            }.getOrNull()
            if (loaded != null) return loaded
        }

        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val kp = kpg.generateKeyPair()
        val certDer = buildSelfSignedX509Der(
            publicKeyEncoded = kp.public.encoded,
            privateKey = kp.private,
            cn = "WaimaiHub"
        )
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer))

        keyFile.writeBytes(kp.private.encoded)
        certFile.writeBytes(certDer)
        return kp.private to cert
    }

    /**
     * 构造最小标准 X.509 v3 DER 自签名证书（SHA256withRSA）。
     */
    private fun buildSelfSignedX509Der(
        publicKeyEncoded: ByteArray,
        privateKey: PrivateKey,
        cn: String
    ): ByteArray {
        val version = derTag(0xA0, derInteger(BigInteger.valueOf(2))) // v3
        val serial = derInteger(BigInteger(64, SecureRandom()).abs().add(BigInteger.ONE))
        // sha256WithRSAEncryption OID: 1.2.840.113549.1.1.11
        val sha256RsaAlg = derSeq(
            derOid(intArrayOf(1, 2, 840, 113549, 1, 1, 11)),
            derNull()
        )
        // CN=<cn> (OID 2.5.4.3)
        val name = derSeq(
            derSet(
                derSeq(
                    derOid(intArrayOf(2, 5, 4, 3)),
                    derUtf8String(cn)
                )
            )
        )
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 60 * 60 * 1000L)
        val notAfter = Date(now + 20L * 365 * 24 * 60 * 60 * 1000L)
        val validity = derSeq(derGeneralizedTime(notBefore), derGeneralizedTime(notAfter))

        val tbs = derSeq(
            version,
            serial,
            sha256RsaAlg,
            name,
            validity,
            name,
            publicKeyEncoded
        )

        val sig = Signature.getInstance("SHA256withRSA")
        sig.initSign(privateKey)
        sig.update(tbs)
        val sigBytes = sig.sign()

        return derSeq(
            tbs,
            sha256RsaAlg,
            derBitString(sigBytes)
        )
    }

    private fun derLength(len: Int): ByteArray {
        if (len < 0x80) return byteArrayOf(len.toByte())
        val tmp = ByteArrayOutputStream()
        var v = len
        while (v > 0) {
            tmp.write(v and 0xFF)
            v = v ushr 8
        }
        val rev = tmp.toByteArray().reversedArray()
        return byteArrayOf((0x80 or rev.size).toByte()) + rev
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        out.write(derLength(content.size))
        out.write(content)
        return out.toByteArray()
    }

    private fun derSeq(vararg items: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        items.forEach { body.write(it) }
        return derTag(0x30, body.toByteArray())
    }

    private fun derSet(vararg items: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        items.forEach { body.write(it) }
        return derTag(0x31, body.toByteArray())
    }

    private fun derInteger(v: BigInteger): ByteArray = derTag(0x02, v.toByteArray())

    private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)

    private fun derBitString(bytes: ByteArray): ByteArray = derTag(0x03, byteArrayOf(0x00) + bytes)

    private fun derUtf8String(s: String): ByteArray = derTag(0x0C, s.toByteArray(Charsets.UTF_8))

    private fun derGeneralizedTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derTag(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
    }

    private fun derOid(nodes: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(nodes[0] * 40 + nodes[1])
        for (i in 2 until nodes.size) {
            var v = nodes[i]
            val stack = IntArray(8)
            var idx = 0
            stack[idx++] = v and 0x7F
            v = v ushr 7
            while (v > 0) {
                stack[idx++] = (v and 0x7F) or 0x80
                v = v ushr 7
            }
            for (j in idx - 1 downTo 0) out.write(stack[j])
        }
        return derTag(0x06, out.toByteArray())
    }
}
