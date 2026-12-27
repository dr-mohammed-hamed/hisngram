package org.telegram.messenger.puregram.config;

public final class PuregramConstants {
    private PuregramConstants() {}

    public static final String PREFS_NAME = "puregram_settings";
    public static final String CACHE_PREFS_NAME = "puregram_content_cache";

    public static final String KEY_AI_PROVIDER = "ai_provider";
    public static final String KEY_AI_API_KEY = "ai_api_key";
    public static final String KEY_AI_BASE_URL = "ai_base_url";
    public static final String KEY_AI_MODEL_NAME = "ai_model_name";

    public static final String KEY_CLOUD_PROVIDER = "cloud_provider";
    public static final String KEY_CLOUD_URL = "cloud_url";
    public static final String KEY_CLOUD_KEY = "cloud_key";

    public static final String KEY_STORIES_FEATURE_ENABLED = "stories_feature_enabled";
    public static final boolean DEFAULT_STORIES_FEATURE_ENABLED = false; // Decisively disabled

    public static final String KEY_COMMUNITY_UNPINNED_PREFIX = "community_unpinned_";
    public static final String KEY_COMMUNITY_CHANNEL_ID_PREFIX = "community_channel_id_";
    public static final String KEY_COMMUNITY_LAST_READ_MSG_ID_PREFIX = "community_last_read_msg_";
    public static final String KEY_COMMUNITY_TARGET_USERNAME = "community_target_username_";
    public static final String DEFAULT_COMMUNITY_CHANNEL_USERNAME = "hisn_org";

    public static final String PROVIDER_AUTO_GATEWAY = "Auto-Gateway";
    public static final String PROVIDER_GEMINI = "Gemini";
    public static final String PROVIDER_GROQ = "Groq";
    public static final String PROVIDER_CEREBRAS = "Cerebras";
    public static final String PROVIDER_OPENROUTER = "OpenRouter";
    public static final String PROVIDER_NVIDIA_NIM = "NvidiaNIM";
    public static final String PROVIDER_OPENAI_COMPATIBLE = "OpenAI-Compatible";

    public static final String DEFAULT_GEMINI_MODEL = "gemma-4-26b-a4b-it";
    public static final String DEFAULT_GROQ_MODEL = "qwen/qwen3.8-27b";
    public static final String DEFAULT_CEREBRAS_MODEL = "qwen-3.8-27b";
    public static final String DEFAULT_OPENROUTER_MODEL = "openrouter/free";
    public static final String DEFAULT_NVIDIA_MODEL = "minimaxai/minimax-m3.1-flash";

    public static final String CLOUD_CLOUDFLARE = "Cloudflare D1";
    public static final String CLOUD_SUPABASE = "Supabase";
    public static final String CLOUD_FIREBASE = "Firebase";
    public static final String CLOUD_CUSTOM_HTTP = "Custom-HTTP";

    public static final String DEFAULT_CLOUDFLARE_URL = "https://puregram-guard-api.workers.dev";
    public static final int PUREGRAM_DESKTOP_UNIGRAM_API_ID = 20448456;

    public static final int MENU_SCAN_CHANNEL_ID = 9991;
    public static final int MENU_REPORT_CHANNEL_ID = 9992;

    /**
     * Clean-verdict floor: a !shouldBan verdict below this confidence (or carrying an
     * empty reason) is treated as UNVERIFIED and routed to fail-closed REVIEW instead
     * of being cached/published as verified-clean (anti-cloud-poisoning guard).
     */
    public static final int MIN_CLEAN_CONFIDENCE = 70;

    public static final String DHIKR_TEXT = "سبحان الله • الحمد لله • لا إله إلا الله • الله أكبر";

    public static final String DEFAULT_SYSTEM_INSTRUCTION =
        "أنت نظام ذكاء اصطناعي متخصص في تحليل قنوات تيليجرام وتصنيفها بدقة لحماية الأطفال والأسرة.\n" +
        "مهمتك تمر بمرحلتين:\n\n" +
        "المرحلة الأولى: تحديد نوع القناة (إسلامية، تاريخية، تعليمية، عامة).\n" +
        "المرحلة الثانية: فحص المحتوى المحظور:\n" +
        "1. المحتوى الإباحي الصريح.\n" +
        "2. المحتوى الإيحائي أو المثير حتى لو لم يكن عرياً كاملاً.\n" +
        "3. مقاطع أو تعليم الرقص.\n" +
        "4. جلسات التصوير الإغرائية أو إبراز مفاتن الجسد بالملابس الفاضحة.\n\n" +
        "قواعد مهمة:\n" +
        "- وجود امرأة عابرة في سياق عام أو إخباري أو تعليمي محتشم ≠ محتوى ممنوع.\n" +
        "- التركيز يكون على الهدف الأساسي للقناة.\n" +
        "أجب حصراً بصيغة JSON التالية:\n" +
        "{\"shouldBan\": boolean, \"reason\": string, \"confidence\": integer, \"details\": string, \"detectedContent\": [string]}";
}
