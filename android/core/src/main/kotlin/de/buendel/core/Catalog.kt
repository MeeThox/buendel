package de.buendel.core

/** Ein Modell, das die App laden kann. Revision und Prüfsumme sind fest, damit nie etwas anderes ankommt. */
data class ModelSpec(
    val id: String,
    val name: String,
    val maker: String,
    val params: String,
    val bytes: Long,
    val note: String,
    val repo: String,
    val revision: String,
    val file: String,
    val sha256: String,
    /** Gesprächsspeicher in MB, gemessen mit llama.cpp: ein fester Teil und einer pro 1024 Token. */
    private val cacheBase: Int = 0,
    private val cachePerK: Int = 32,
) {
    fun cache(context: Int): Long = (cacheBase + cachePerK * (context / 1024L)) * 1024 * 1024

    val url: String get() = "https://huggingface.co/$repo/resolve/$revision/$file"
}

/**
 * Ein Bildmodell besteht aus drei Dateien: Eine versteht die Beschreibung, eine malt, und eine macht aus dem Ergebnis
 * Bildpunkte. [card] ist der Speicher, der auf der Grafikkarte dafür frei sein muss. Gemessen: Mit 3 GB klappt es, und mit
 * den 5,4 GB, die es am liebsten nimmt, geht es nur wenige Sekunden schneller.
 */
class PictureSpec(
    val id: String, val name: String, val maker: String, val note: String, val steps: Int, val phoneSteps: Int, val card: Long,
    val text: ModelSpec, val paint: ModelSpec, val pixels: ModelSpec,
) {
    val parts = listOf(text, paint, pixels)
    val bytes = parts.sumOf { it.bytes }
}

object Catalog {
    /** Auch hier gilt: Dateien, Größen und Prüfsummen nie ändern. */
    val pictures = PictureSpec(
        "flux.2-klein-4b", "FLUX.2 klein", "Black Forest Labs", "Malt nach deiner Beschreibung, Fotos wie Zeichnungen. Versteht Deutsch.", steps = 4, phoneSteps = 2, card = 3_600_000_000,
        text = ModelSpec(
            "flux.2-klein-4b-text", "Textverständnis", "Alibaba", "4 Mrd.", 2_497_281_312, "",
            "unsloth/Qwen3-4B-GGUF", "22c9fc8a8c7700b76a1789366280a6a5a1ad1120",
            "Qwen3-4B-Q4_K_M.gguf", "f6f851777709861056efcdad3af01da38b31223a3ba26e61a4f8bf3a2195813a",
        ),
        paint = ModelSpec(
            "flux.2-klein-4b-malen", "FLUX.2 klein 4B", "Black Forest Labs", "4 Mrd.", 2_460_378_560, "",
            "leejet/FLUX.2-klein-4B-GGUF", "3b1f5a9dc3abb32238b053aeb3d823c30afdacbd",
            "flux-2-klein-4b-Q4_0.gguf", "d1023499ef3f2f82ff7c50e6778495195c1b6cc34835741778868428111f9ff4",
        ),
        pixels = ModelSpec(
            "flux.2-klein-4b-pixel", "Bildpunkte", "Black Forest Labs", "", 249_519_092, "",
            "black-forest-labs/FLUX.2-small-decoder", "a3efc24f613ef42d9428af62fdbd6f5fd8856c4a",
            "full_encoder_small_decoder.safetensors", "ea4273f02d1fafbf8e1d1c2cf6018ed8748652eb0bf34f2dd91171f16f15ab62",
        ),
    )

    /**
     * Vom kleinsten zum stärksten. Die Reihenfolge entscheidet über die Empfehlung.
     *
     * Datei, Größe und Prüfsumme eines Modells nie ändern: Wer es schon hat, müsste es sonst nach dem Update neu laden.
     */
    val models = listOf(
        ModelSpec(
            "qwen3.5-2b", "Qwen 3.5 2B", "Alibaba", "2 Mrd.", 1_280_835_840,
            "Antwortet am schnellsten. Gut zum Ausprobieren.",
            "unsloth/Qwen3.5-2B-GGUF", "f6d5376be1edb4d416d56da11e5397a961aca8ae",
            "Qwen3.5-2B-Q4_K_M.gguf", "aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223", cacheBase = 19, cachePerK = 12,
        ),
        ModelSpec(
            "qwen3.5-4b", "Qwen 3.5 4B", "Alibaba", "4 Mrd.", 2_740_937_888,
            "Guter Alltag: Texte, Fragen, Übersetzungen.",
            "unsloth/Qwen3.5-4B-GGUF", "e87f176479d0855a907a41277aca2f8ee7a09523",
            "Qwen3.5-4B-Q4_K_M.gguf", "00fe7986ff5f6b463e62455821146049db6f9313603938a70800d1fb69ef11a4", cacheBase = 50, cachePerK = 32,
        ),
        ModelSpec(
            "qwen3.5-9b", "Qwen 3.5 9B", "Alibaba", "9 Mrd.", 5_680_522_464,
            "Deutlich klüger. Füllt ein starkes Handy ganz.",
            "unsloth/Qwen3.5-9B-GGUF", "3885219b6810b007914f3a7950a8d1b469d598a5",
            "Qwen3.5-9B-Q4_K_M.gguf", "03b74727a860a56338e042c4420bb3f04b2fec5734175f4cb9fa853daf52b7e8", cacheBase = 50, cachePerK = 32,
        ),
        ModelSpec(
            "gemma-4-12b", "Gemma 4 12B", "Google", "12 Mrd.", 7_121_861_440,
            "Stark in Sprache. Rechnet pro Wort am meisten, also eher langsam.",
            "unsloth/gemma-4-12b-it-GGUF", "fc034cfff751157913579611efad8462ac1be606",
            "gemma-4-12b-it-Q4_K_M.gguf", "0a270ec9fe6b34f4a0d33992b6135117b484ebc4766ab76b51d4ae8c457e4c42", cacheBase = 480, cachePerK = 16,
        ),
        ModelSpec(
            "gpt-oss-20b", "gpt-oss 20B", "OpenAI", "20 Mrd.", 11_624_759_488,
            "Braucht viel Speicher, rechnet pro Wort aber wenig. Ideal für ein Bündel.",
            "unsloth/gpt-oss-20b-GGUF", "d449b42d93e1c2c7bda5312f5c25c8fb91dfa9b4",
            "gpt-oss-20b-Q4_K_M.gguf", "c27536640e410032865dc68781d80a08b98f8db5e93575919af8ccc0568aeb4f", cacheBase = 18, cachePerK = 24,
        ),
        ModelSpec(
            "gemma-4-26b", "Gemma 4 26B", "Google", "26 Mrd.", 13_597_177_568,
            "Sehr stark und für seine Größe flott. Für zwei bis drei Handys oder einen PC.",
            "unsloth/gemma-4-26B-A4B-it-GGUF", "c099eb48e663fd284577b04978a94ffccb261841",
            "gemma-4-26B-A4B-it-UD-IQ4_XS.gguf", "babd1e389d386352f71600765d37390f7dc993fbfad6725caccf996ffe34aecf", cacheBase = 300, cachePerK = 20,
        ),
        ModelSpec(
            "qwen3.6-35b", "Qwen 3.6 35B", "Alibaba", "35 Mrd.", 17_730_509_792,
            "Die oberste Stufe. Ab drei Handys oder mit PC.",
            "unsloth/Qwen3.6-35B-A3B-GGUF", "a483e9e6cbd595906af30beda3187c2663a1118c",
            "Qwen3.6-35B-A3B-UD-IQ4_XS.gguf", "649d7508507b84638732c4f52c24c8b15843c6dca2f3ff793ae07c14a67ebbb3", cacheBase = 63, cachePerK = 20,
        ),
    )
}
