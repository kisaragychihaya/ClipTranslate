package dev.cliptranslate.ocr

/**
 * 内置 PP-OCRv5 Mobile 识别模型目录。所有语系共用同一个 `PP_OCRv5_mobile_det` 检测模型，
 * 仅切换识别模型（`rec`）与字典文件；默认 `CJK_EN` 使用内置编译字典 `ppocrv5_dict.h`
 * 与 FP16 推理，其余 5 个多语言模型使用 `assets/ocr/ppocr_keys_*.txt` 与 FP32 推理。
 */
enum class OcrScript(
    val id: String,
    val displayName: String,
    val recParamAsset: String,
    val recBinAsset: String,
    val keysAsset: String,
    val recUseFp16: Boolean,
) {
    CJK_EN(
        id = "cjk_en",
        displayName = "中 / 英 / 日",
        recParamAsset = "ocr/PP_OCRv5_mobile_rec.ncnn.param",
        recBinAsset = "ocr/PP_OCRv5_mobile_rec.ncnn.bin",
        keysAsset = "",
        recUseFp16 = true,
    ),
    KOREAN(
        id = "korean",
        displayName = "韩语",
        recParamAsset = "ocr/korean_PP-OCRv5_mobile_rec.param",
        recBinAsset = "ocr/korean_PP-OCRv5_mobile_rec.bin",
        keysAsset = "ocr/ppocr_keys_korean.txt",
        recUseFp16 = false,
    ),
    CYRILLIC(
        id = "cyrillic",
        displayName = "俄语 / 西里尔",
        recParamAsset = "ocr/cyrillic_PP-OCRv5_mobile_rec.param",
        recBinAsset = "ocr/cyrillic_PP-OCRv5_mobile_rec.bin",
        keysAsset = "ocr/ppocr_keys_cyrillic.txt",
        recUseFp16 = false,
    ),
    THAI(
        id = "th",
        displayName = "泰语",
        recParamAsset = "ocr/th_PP-OCRv5_mobile_rec.param",
        recBinAsset = "ocr/th_PP-OCRv5_mobile_rec.bin",
        keysAsset = "ocr/ppocr_keys_th.txt",
        recUseFp16 = false,
    ),
    LATIN(
        id = "latin",
        displayName = "拉丁语系（欧语）",
        recParamAsset = "ocr/latin_PP-OCRv5_mobile_rec.param",
        recBinAsset = "ocr/latin_PP-OCRv5_mobile_rec.bin",
        keysAsset = "ocr/ppocr_keys_latin.txt",
        recUseFp16 = false,
    ),
    GREEK(
        id = "el",
        displayName = "希腊语",
        recParamAsset = "ocr/el_PP-OCRv5_mobile_rec.param",
        recBinAsset = "ocr/el_PP-OCRv5_mobile_rec.bin",
        keysAsset = "ocr/ppocr_keys_el.txt",
        recUseFp16 = false,
    );

    companion object {
        fun fromId(id: String?): OcrScript =
            entries.firstOrNull { it.id == id } ?: CJK_EN
    }
}
