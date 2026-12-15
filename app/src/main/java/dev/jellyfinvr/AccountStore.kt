package dev.jellyfinvr

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The first saved profile is the last one selected. Never persist passwords or link codes. */
internal class AccountStore(
    directory: File,
    private val key: () -> SecretKey = ::profileKey
) {
    private val file = AtomicFile(File(directory, "profiles.bin"))

    fun read(): List<Account> {
        if (!file.baseFile.exists()) return emptyList()
        val bytes = file.readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        val profiles = JSONArray(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
        return List(profiles.length()) {
            val data = profiles.getJSONObject(it)
            Account(data.getString("server"), data.getString("id"), data.getString("name"),
                data.getString("token"), data.getString("device"))
        }
    }

    fun write(accounts: List<Account>) {
        if (accounts.isEmpty()) {
            file.delete()
            check(!file.baseFile.exists())
            return
        }
        val profiles = JSONArray()
        for (account in accounts) {
            profiles.put(JSONObject().put("server", account.server).put("id", account.userId)
                .put("name", account.name).put("token", account.token).put("device", account.deviceId))
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        check(cipher.iv.size == 12)
        val encrypted = cipher.iv + cipher.doFinal(profiles.toString().toByteArray())
        val output = file.startWrite()
        try {
            output.write(encrypted)
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }
}

private fun profileKey(): SecretKey {
    val alias = "jellyfinvr.profiles.v1"
    val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (keys.getKey(alias, null) as? SecretKey)?.let { return it }
    val builder = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        .apply { init(builder.build()) }.generateKey()
}
