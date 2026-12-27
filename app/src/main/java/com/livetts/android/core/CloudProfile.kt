package com.livetts.android.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Only explicitly saved profiles survive process death. A profile never goes into backup or logs. */
internal class CloudProfile(ctx:Context) {
    private val file=AtomicFile(File(ctx.noBackupFilesDir,"cloud-profile-v1"))
    private val alias="livetts.cloud.v1"
    private fun vault()=KeyStore.getInstance("AndroidKeyStore").apply {load(null)}
    private fun existing()=vault().getKey(alias,null) as? SecretKey
    private fun create():SecretKey {
        val generator=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return generator.generateKey()
    }
    fun read():CloudChat.Session? {
        val bytes=try {file.openRead().use {it.readBytes()}} catch(_:java.io.FileNotFoundException) {return null}
        return decrypt(bytes,requireNotNull(existing()))
    }
    fun save(s:CloudChat.Session) {
        val secret=existing() ?: create()
        val bytes=encrypt(s,secret)
        val out=file.startWrite()
        try {
            out.write(bytes)
            file.finishWrite(out)
        } catch(e:Exception) {file.failWrite(out);throw e}
        check(file.readFully().contentEquals(bytes))
    }
    fun clear() {
        file.delete()
        check(!file.baseFile.exists())
        vault().deleteEntry(alias)
    }
    companion object {
        fun encrypt(s:CloudChat.Session,key:SecretKey):ByteArray {
            val cipher=Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE,key)
            val bytes=JSONObject().put("url",s.endpoint).put("model",s.model).put("token",s.token).toString().toByteArray()
            require(cipher.iv.size==12)
            return cipher.iv+cipher.doFinal(bytes)
        }
        fun decrypt(bytes:ByteArray,key:SecretKey):CloudChat.Session {
            require(bytes.size>28)
            val cipher=Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,bytes,0,12))
            val o=JSONObject(cipher.doFinal(bytes,12,bytes.size-12).decodeToString())
            return CloudChat.profile(o.getString("url"),o.getString("model"),o.getString("token"))
        }
    }
}
