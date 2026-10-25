# خطة إصلاح: تسمم الكلاود بأحكام فحص فاشلة (PuregramGuard Verdict Pipeline)
> ArtifactMetadata: {RequestFeedback: true, UserFacing: true}
> الحالة: **تم التنفيذ والتحقق — BUILD SUCCESSFUL** (`:TMessagesProj:compileDebugJavaWithJavac`, 1m 7s)
> مراجعة خصومية: ذاتية شاملة (تعذّر إطلاق وكيل التدقيق المستقل — Harness: reasoning level غير محدد)
> (خطة Pre-Open Gate v2 المنجزة في implementation_plan.md لم تُمَس — هذه خطة منفصلة لنفس المنظومة)

## 1. السبب الجذري (مثبت بالأدلة)

**المشكلة**: قناة إباحية (@random_porn) فشل فحصها الذكي، فطُبّق حكم فارغ افتراضي
(`shouldBan=false, confidence=0%, reason=`) كأنه حكم حقيقي، و**حُفظ في الكلاود
كصف نظيف `isBanned=false, isReview=false`** — تسمم بيانات المشتركة: كل عميل آخر
يستعلم من الكلاود سيفتح القناة معتقداً أنها مفحوصة ونظيفة.

**سلسلة الأدلة (سجل 10-24 ↔ كود HEAD قبل تعديلات working tree الحالية):**

| السجل | التفسير |
|---|---|
| `[AI_SAMPLING] ... Gemini` | بدأ الفحص بسواقط Gemini |
| `[AI_VERDICT] confidence=0%, reason=` | بصمة `ChannelScanResult.error()` حرفياً (حكم النموذج الحقيقي يحمل reason بنص دائماً) |
| غياب `[AI_ERROR]` | يستبعد فشل HTTP/المفتاح (catch → onError حتى في الكود القديم) — الفشل **داخل parse** |
| `[CACHE_UPDATE] allowed=false` | الكود القديم: `allowed = !hasError && !shouldBan` = false — الفشل المغلق محلياً (الجزء الصحيح الوحيد) |
| `[CLOUD_SAVE] isBanned=false, isReview=false` | saveToCloud القديم كان يرفض `result == null` فقط — فمرت النتيجة الفاشلة للكلاود **كنظيفة موثقة** |

**المحفّز**: رد Gemini غير قابل للتحويل إلى JSON (أسوار ```json أو حجب أمني بمحتوى فارغ).
الماسح القديم لم يكن يزيل الأسوار ولا يفحص `promptFeedback.blockReason` / `finishReason`.

**حالة الـ working tree**: يحتوي إصلاحاً جزئياً غير مرفوع (جلسة سابقة): إزالة الأسوار،
معالجة SAFETY، توجيه hasError→onError، رفض hasError في saveToCloud، حوار إعادة محاولة،
ومسار Telegram-Native fast-path. يغلق ثغرة التسمم الأساسية لكن **تبقى 3 فجوات**:

- **G1**: `finishReason=PROHIBITED_CONTENT` (فلتر Google الصلب غير القابل للتعطيل عبر
  safetySettings) غير معالَج — قناة إباحية قد ترجع "خطأ فارغ" بدل حكم منع.
- **G2**: لا سلسلة fallback بين السواقط الثلاثة (Gemini/Groq/OpenAI-compatible) —
  فشل Gemini العابر يوقف المسار رغم توفر سواقط مهيأة.
- **G3**: حكم نظيف بثقة صفرية (مثل `{"shouldBan": false, "confidence": 0}`) يُحفظ
  في الكلاود كنظيف موثق — نفس نمط التسمم بنسخة أخف.

## 2. معايير القبول (Given - When - Then)

- **S1 أسوار markdown**: Given رد ` ```json {...} ``` ` / Then JSON صالح بلا خطأ (موجود في WT — يُثبَّت).
- **S2 حجب الإدخال**: Given `promptFeedback.blockReason=SAFETY` / Then shouldBan=true, confidence=100, صف كلاود isBanned=true (موجود — يُثبَّت).
- **S3 الفلتر الصلب**: Given `candidates[0].finishReason=PROHIBITED_CONTENT` / Then حكم منع بأسلوب S2 (**جديد G1**).
- **S4 فشل عابر**: Given HTTP 500 من Gemini وGroq مهيأ / Then توجيه تلقائي لنفس العينات `ChannelScanData` إلى Groq مع سجل `AI_FALLBACK` (**جديد G2**).
- **S5 استنفاد السواقط**: Given فشل كل المهيأة / Then onError + حوار إعادة محاولة، **بدون** أي كتابة في RAM cache أو الكلاود.
- **S6 نظيف غير مؤكد**: Given `shouldBan=false, confidence=30` / Then markReview (fail-closed) + صف كلاود isReview=true (**جديد G3**).
- **S7 نظيف مؤكد**: Given `shouldBan=false, confidence=90` / Then allowed=true كما اليوم (لا تغيير سلوك).
- **S8 رمادي**: Given `shouldBan=true, confidence=60` / Then REVIEW fail-closed (سلوك قائم يُحفظ).
- **S9 لا سواقط مهيأة**: Then رسالة عربية صريحة، لا سقوط صامت.

## 3. المهام الذرية

**Phase 1 — العقود**
- [x] 1.1 `PuregramConstants`: `MIN_CLEAN_CONFIDENCE = 50` مع تعليق قاعدة الرمادي النظيف.
- [x] 1.2 `ChannelScanResult`: إضافة `isUnverified()` (ثقة < 50 **أو reason فارغ**) + `isFailClosedReview()`.

**Phase 2 — السواقط**
- [x] 2.1 `GeminiDriver.parseGeminiResponse`: معالجة `finishReason=PROHIBITED_CONTENT` بأسلوب SAFETY (منع + confidence=100 + details يذكر PROHIBITED_CONTENT).

**Phase 3 — المنسق (fallback chain)**
- [x] 3.1 `AIChannelAnalyzer`: جلب العينات مرة واحدة ثم `dispatchWithFallback` عبر قائمة سواقط مرتبة (المفعّل أولاً ثم Gemini→Groq→OpenAI لمن هو مهيأ)؛ onError → التالي؛ الاستنفاد → onError الأصلي. سجلات `AI_SAMPLING`/`AI_FALLBACK`. لا حلقات ولا سواقط غير مهيأة.

**Phase 4 — الكلاود/الكاش**
- [x] 4.1 `CloudChannelSaver.saveToCloud`: `isFailClosedReview()` → markReview + صف review للكلاود.
- [x] 4.2 `[CLOUD_SAVE]` يطبع `classification=blocked|review|allowed` النهائي.
- [x] 4.3 توحيد التصنيف في السواقط السحابية الأربعة (Cloudflare/Supabase/Firebase/GenericHTTP) على `isFailClosedReview` — دونها كان المحلي يقفل والسحابة تكتب allowed.

**Phase 5 — نظافة ومراجعة**
- [x] 5.1 `.gitignore`: `TMessagesProj/src/main/java/graphify-out/`.
- [x] 5.2 مراجعة خصومية (ذاتية — مسار وكيل التدقيق مستقل معطّل بضبط harness) + `compileDebugJavaWithJavac` = BUILD SUCCESSFUL.
- [x] 5.3 الاختبارات: **موثق غياب النفق** — TMessagesProj_AppTests وحدة تطبيق بـ androidTest (تشغيل على جهاز فقط)، لا JUnit JVM. إنشاء نفق جديد = مهمة منفصلة خارج نطاق هذا الإصلاح.

## 4. جولة التحقق الميداني (سجل جهاز حقيقي 10-25 09:55)

- [x] **الهدف الأساسي محقق**: قناة الحادثة @random_porn التُقطت بمسار Telegram-Native fast-path → `classification=blocked, confidence=100%` → `CLOUD_POST status=blocked` → **HTTP 200** — الصف في D1 صار محظوراً (عكس تسمم الأمس تماماً).
- [x] سجل `[CLOUD_SAVE]` الجديد (classification) يعمل.
- [x] `currentGateLocked=false` في `[UI_REACTION]`: ليس خللاً — السطر يطبع الحالة قبل المعالجة، والحدث عالمي يصل لكل ChatActivity حية؛ منطق الطرد الحي (L3329-3384) يقارن المعرف بالشات المفتوح قبل القفل.
- [x] **إصلاح إضافي من السجل**: إعادة الفحص على قناة محظورة أصلاً كانت تعيد دورة الحظر كاملة (كاش + بث + POST) عند كل ضغطة — 3 مرات في 15 ثانية. `startScan` الآن يتخطى `saveToCloud` عندما تكون الحالة BLOCKED أصلاً (أعلام تيليجرام لن تنقلب بإعادة فحص) + BUILD SUCCESSFUL.
- [ ] مسارات لم يمارسها هذا السجل (متوقع): هيورية الكلمات (المخالفة الأصلية سبقتها)، fallback chain، PROHIBITED_CONTENT، أقنعة الفيديو — تُختبر بقناة مشبوهة بلا أعلام تيليجرام.

## 5. بنود مُتبنّاة من تحليل الوكيل الثاني (Gemini) بعد نقدها

- [x] أقنعة الفيديو/GIF في `AIChannelFetcher` (فرع `TL_messageMediaDocument` مع فلتر mime فيديو/جيف وحارس `TL_fileLocationUnavailable`) — ثغرة صحيحة عندهم، ليست سبب حادثة 10-24 لكنها تحسين كشف حقيقي.
- [x] قاعدة السبب الفارغ ضمن `isUnverified()`.
- [x] هيورية كلمات العنوان/المعرف — **بنسخة REVIEW الآمنة**: قائمة منقّاة فقط (porn/porno/pornhub/xxx/nsfw/hentai + اباحي/سكس) بحدود كلمات، مستبعدة sex/adult (Sussex/sex-ed)، مفعّلة لأول لقاء فقط (UNKNOWN gate) حتى يبقى زر "إعادة الفحص" قادراً على فضّ الإيجابية الكاذبة عبر فحص AI حقيقي.

## 6. البديلان المعماريان (مقارنة stop-think)

| البديل | الوصف | القرار |
|---|---|---|
| A | fallback على مستوى المنسق مع إعادة استخدام العينات — لا إعادة جلب رسائل، تغيير موضعي في AIChannelAnalyzer فقط | **معتمد** |
| B | كل driver يعرف التالي (سلسلة داخل السواقط) — اقتران بين السواقط، صعوبة اختبار، خطر حلقات | مرفوض |

## 7. أوضاع الفشل الثلاثة (Red-Team) وتحييدها

1. **حجب Google يصبح حظراً عالمياً بثقة 100**: SAFETY/PROHIBITED قد تصيب قناة شبه بريئة → حظر سحابي شامل. التحييد: الصف يحمل reason/details صريحة (Safety Block) وقابلة للمراجعة اليدوية؛ سياسة الجلسة السابقة (SAFETY→ban) تُحافَظ عليها لاتساق المنتج المضاد للإباحية.
2. **حلقة fallback عند نفاد الإعداد**: كل السواقط غير مهيأة → تكرار. التحييد: فلترة `isConfigured()` قبل بناء السلسلة + رسالة صريحة عند الاستنفاد (S9) — لا حلقات ولا إعادة تجربة نفس السواقط.
3. **سباق مؤقت 60ث مع رد متأخر**: رد AI بعد انتهاء المؤقت يحدّث الكاش ويستدعي حوارات على fragment ميت. التحييد (خارج النطاق، موصى به لاحقاً): شرط `fragment.isAdded()` قبل الحوارات — الكاش والكلاود يبقيان صحيحين بالحالتين.
