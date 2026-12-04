package com.paopao.play.core

import android.content.Context
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import com.shilapi.xcertplay.transport.LockdownPairRecord
import java.io.File
import java.security.MessageDigest

/**
 * 车机身份、和 iPhone 的配对记录。iPhone 只认第一次「信任」时的记录，
 * 丢了就要用户在手机上重新点信任，所以单独放一个文件，不跟设置混在一起。
 */
object PairingVault {
    private const val PREFS = "paoplay_pairing"

    fun identity(context: Context): AirPlayIdentity {
        val prefs = prefs(context)
        val privateKey = prefs.getString("identity_private", null)
        val publicKey = prefs.getString("identity_public", null)
        val pairingId = prefs.getString("pairing_id", null)
        if (privateKey != null && publicKey != null && pairingId != null) {
            return AirPlayIdentity(privateKey.decodeHex(), publicKey.decodeHex(), pairingId)
        }
        return AirPlayIdentity.generate().also { identity ->
            prefs.edit()
                .putString("identity_private", identity.privateKey.toHex())
                .putString("identity_public", identity.publicKey.toHex())
                .putString("pairing_id", identity.pairingId)
                .apply()
        }
    }

    /** 由身份公钥推出的稳定 MAC 形式的设备号，iPhone 用它认出这台车机。 */
    fun deviceId(identity: AirPlayIdentity): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(identity.publicKey).take(6).toByteArray()
        bytes[0] = ((bytes[0].toInt() and 0xfc) or 0x02).toByte()
        return bytes.joinToString(":") { "%02X".format(it.toInt() and 0xff) }
    }

    fun pairings(context: Context): PairingStore {
        val app = context.applicationContext
        val prefs = prefs(app)
        val store = PairingStore { id, key -> savePairing(app, id, key) }
        for (id in prefs.getStringSet("pairing_ids", emptySet()).orEmpty()) {
            prefs.getString("pairing.$id", null)?.let { store.save(id, it.decodeHex()) }
        }
        return store
    }

    private fun savePairing(context: Context, id: String, key: ByteArray) {
        val prefs = prefs(context)
        val ids = prefs.getStringSet("pairing_ids", emptySet()).orEmpty().toMutableSet().apply { add(id) }
        prefs.edit().putString("pairing.$id", key.toHex()).putStringSet("pairing_ids", ids).apply()
    }

    fun lockdownRecord(context: Context): LockdownPairRecord? {
        val p = prefs(context)
        val values = LOCKDOWN_KEYS.map { p.getString(it, null) ?: return null }
        return runCatching {
            LockdownPairRecord.restore(
                hostId = values[0],
                systemBuid = values[1],
                wifiMacAddress = values[2],
                devicePublicKeyPem = values[3].decodeHex(),
                deviceCertificatePem = values[4].decodeHex(),
                hostPrivateKeyPem = values[5].decodeHex(),
                hostCertificatePem = values[6].decodeHex(),
                rootPrivateKeyPem = values[7].decodeHex(),
                rootCertificatePem = values[8].decodeHex(),
            )
        }.getOrNull()
    }

    fun saveLockdownRecord(context: Context, record: LockdownPairRecord) {
        val values = listOf(
            record.hostId, record.systemBuid, record.wifiMacAddress,
            record.devicePublicKeyPem.toHex(), record.deviceCertificatePem.toHex(),
            record.hostPrivateKeyPem.toHex(), record.hostCertificatePem.toHex(),
            record.rootPrivateKeyPem.toHex(), record.rootCertificatePem.toHex(),
        )
        val editor = prefs(context).edit()
        LOCKDOWN_KEYS.zip(values).forEach { (key, value) -> editor.putString(key, value) }
        editor.apply()
    }

    fun clearLockdownRecord(context: Context) {
        val editor = prefs(context).edit()
        LOCKDOWN_KEYS.forEach(editor::remove)
        editor.apply()
    }

    /** 把打包进来的认证身份装到私有目录；没带身份的源码包返回 false。 */
    @Synchronized
    fun installAuthentication(context: Context): Boolean {
        val target = File(context.noBackupFilesDir, LocalMfiAuthenticationClient.DIRECTORY)
        return runCatching {
            if (!target.exists()) {
                val staging = File(context.noBackupFilesDir, "offline-mfi-staging")
                staging.deleteRecursively()
                check(staging.mkdirs())
                try {
                    for (name in listOf("identity.pk8", "certificate.p7b")) {
                        val file = File(staging, name)
                        context.assets.open("offline-mfi/$name").use { input ->
                            file.outputStream().use { input.copyTo(it) }
                        }
                        file.setReadable(false, false)
                        file.setReadable(true, true)
                    }
                    LocalMfiAuthenticationClient.load(staging)
                    check(staging.renameTo(target))
                } finally {
                    staging.deleteRecursively()
                }
            }
            LocalMfiAuthenticationClient.load(target)
            true
        }.getOrDefault(false)
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val LOCKDOWN_KEYS = listOf(
        "lockdown_host_id", "lockdown_system_buid", "lockdown_wifi_mac", "lockdown_device_public",
        "lockdown_device_cert", "lockdown_host_private", "lockdown_host_cert", "lockdown_root_private",
        "lockdown_root_cert",
    )

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun String.decodeHex(): ByteArray = ByteArray(length / 2) { i ->
        substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
}
