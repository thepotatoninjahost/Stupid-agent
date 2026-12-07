package host.vorv.llm

import com.geniex.sdk.bean.ModelPaths
import com.geniex.sdk.bean.ModelType
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Code review finding 168: the bytes shown for the on-phone model must be
 * measured on disk, not taken from the catalogue.
 *
 * This covers the measurement itself (a real file, a missing file, no model,
 * a directory). The decision to use it instead of `approxBytes` is covered by
 * `host.vorv.AgentViewModelLocalBytesTest`, which fails on the old code.
 */
class ModelManagerBytesTest {

    @Test
    fun `the measured size is the file's length`() {
        val file = Files.createTempFile("model", ".gguf").toFile()
        try {
            file.writeBytes(ByteArray(1234) { 7 })
            assertEquals(1234L, ModelManager.measuredBytes(paths(file.absolutePath)))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `no model on disk measures zero`() {
        assertEquals(0L, ModelManager.measuredBytes(null))
        val missing = File(Files.createTempDirectory("models").toFile(), "not-there.gguf")
        assertEquals(0L, ModelManager.measuredBytes(paths(missing.absolutePath)))
    }

    @Test
    fun `a directory is not a model`() {
        val dir = Files.createTempDirectory("model-dir").toFile()
        try {
            assertEquals(0L, ModelManager.measuredBytes(paths(dir.absolutePath)))
        } finally {
            dir.delete()
        }
    }

    private fun paths(modelPath: String): ModelPaths {
        val file = File(modelPath)
        return ModelPaths(
            model_path = modelPath,
            model_dir = file.parent ?: "",
            model_name = file.name,
            runtime_id = "llama_cpp",
            model_type = ModelType.LLM,
        )
    }
}
