package org.phononai.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * supports_tools must come from the model's own chat template (llama-server
 * runs --jinja), not from the fact that the HTTP API accepts a `tools` field.
 */
class ModelToolsCapabilityTest {

    private val toolsTemplate = """
        {%- if tools %}
          {%- for tool in tools %}
            tool: {{ tool.function.name }}
          {%- endfor %}
        {%- endif %}
        {%- for message in messages %}
          {%- if message.role == "tool" %}{{ message.content }}{% endif %}
          {{ message.content }}
        {%- endfor %}
    """.trimIndent()

    private val plainTemplate = """
        {%- for message in messages %}
          {{ message['role'] }}: {{ message['content'] }}
        {%- endfor %}
    """.trimIndent()

    private class GgufBuilder {
        private val out = ByteArrayOutputStream()

        fun start(kvCount: Int) {
            out.write("GGUF".toByteArray(Charsets.US_ASCII))
            u32(3)
            u64(0)
            u64(kvCount.toLong())
        }

        fun string(key: String, value: String) {
            writeString(key)
            u32(8)
            writeString(value)
        }

        fun stringArray(key: String, values: List<String>) {
            writeString(key)
            u32(9)
            u32(8)
            u64(values.size.toLong())
            for (value in values) writeString(value)
        }

        fun writeTo(file: File) {
            file.writeBytes(out.toByteArray())
        }

        private fun writeString(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            u64(bytes.size.toLong())
            out.write(bytes)
        }

        private fun u32(value: Long) {
            for (i in 0 until 4) out.write(((value ushr (8 * i)) and 0xff).toInt())
        }

        private fun u64(value: Long) {
            for (i in 0 until 8) out.write(((value ushr (8 * i)) and 0xff).toInt())
        }
    }

    private fun gguf(template: String): File {
        val builder = GgufBuilder()
        builder.start(kvCount = 3)
        builder.string("general.name", "test-model")
        builder.stringArray("tokenizer.ggml.tokens", listOf("a", "b", "c"))
        builder.string("tokenizer.chat_template", template)
        val file = File.createTempFile("phonon-template-", ".gguf")
        file.deleteOnExit()
        builder.writeTo(file)
        return file
    }

    @Test
    fun `tools-capable template is detected`() {
        assertTrue(ModelTemplateCapability.supportsTools(toolsTemplate))
        val file = gguf(toolsTemplate)
        assertEquals(toolsTemplate, ModelTemplateCapability.chatTemplate(file))
        assertTrue(ModelTemplateCapability.supportsTools(file))
    }

    @Test
    fun `non-tools model is reported unsupported`() {
        assertFalse(ModelTemplateCapability.supportsTools(plainTemplate))
        val file = gguf(plainTemplate)
        assertEquals(plainTemplate, ModelTemplateCapability.chatTemplate(file))
        assertFalse(ModelTemplateCapability.supportsTools(file))
        assertFalse(ModelTemplateCapability.supportsTools(File("/no/such/model.gguf")))
    }

    @Test
    fun `missing or unreadable template is unknown and therefore false`() {
        assertFalse(ModelTemplateCapability.supportsTools(null))
        assertFalse(ModelTemplateCapability.supportsTools(""))
        val garbage = File.createTempFile("phonon-template-bad-", ".gguf")
        garbage.deleteOnExit()
        garbage.writeBytes(byteArrayOf(1, 2, 3, 4))
        assertNull(ModelTemplateCapability.chatTemplate(garbage))
        assertFalse(ModelTemplateCapability.supportsTools(garbage))
    }
}
