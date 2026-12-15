package com.wangzan101.mika.backup

import com.wangzan101.mika.settings.AesGcmKeyCipher
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Base64
import javax.crypto.KeyGenerator
import javax.xml.parsers.DocumentBuilderFactory

class MediaServiceKeyBackupTest {
    private fun cipher() = KeyGenerator.getInstance("AES").generateKey().let { key -> AesGcmKeyCipher { key } }

    @Test fun serviceKeysAreReencryptedIndividuallyOnAnotherDevice() {
        val source = cipher()
        val target = cipher()
        val file = "feature_flags.xml"
        val secret = "key<&>"
        val encrypted = Base64.getEncoder().encodeToString(source.encrypt(secret.toByteArray()))
        for (key in listOf("image_service_keys", "video_service_keys")) {
            val xml = """<map><string name="$key">{"first":"$encrypted","broken":"!"}</string></map>"""
            val (plain, aliases, skipped) = BackupPrefs.transformForExport(xml.toByteArray(), file) { source }
            assertEquals(mapOf(key to "mika-provider-keys"), aliases)
            assertEquals(listOf("$key.broken"), skipped)

            val restored = BackupPrefs.transformForImport(plain, file, aliases) { target }
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(restored.inputStream())
            val values = Json.decodeFromString<Map<String, String>>(doc.getElementsByTagName("string").item(0).textContent)
            assertEquals(setOf("first"), values.keys)
            assertEquals(secret, String(target.decrypt(Base64.getDecoder().decode(values.getValue("first")))))
        }
    }
}
