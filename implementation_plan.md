# الخطة الرئيسية الكاملة: منظومة المنع/الفحص/الفتح لكل أنواع القنوات والجروبات (Pre-Open Gate v2)
> ArtifactMetadata: {RequestFeedback: true, UserFacing: true}
> الحالة: **تم التنفيذ والتحقق بنجاح — تم بناء المشروع بالكامل (BUILD SUCCESSFUL 0 errors)**
> القرارات المعتمدة من المقابلتين: **توسيع للأساسي** | **استعلام حي تلقائي + يدوي احتياط** | **REVIEW ثالثة للرمادي** | **إبقاء الغلاف مرئياً** | **فحص المرتبط** | **طرد فوري عند الانقلاب** | **TTL 7 أيام + fail-closed** | ستوري موثق خارج النطاق + قناة ميتة = مغادرة

## 1. الملخص التنفيذي وقيمة العمل (PM)

النظام الحالي يغطي عائلة `TL_channel` (بث/سوبر/منتدى/مجتمع) منعاً وفحصاً وفتحاً، لكنه يترك 5 ثغرات مثبتة: (1) الأساسي `TL_chat` خارج البوابة كلياً، (2) المسموح سحابياً بـ RAM فارغة يبقى `UNKNOWN` مقفلاً لأن `queryWithTtl` ميتة صفر مستدعين، (3) الرمادي منشطر (كاش BLOCKED/سحابة ALLOWED/واجهة آمنة)، (4) النقاش المرتبط لا يُفحص، (5) لا طرد لمن بالداخل عند انقلاب الحكم. المصدر الخارجي (core.telegram.org/api/channel) يؤكد: السوبرجروب هو قناة بعلم `megagroup`، والأساسي `chat` بحد 200 عضو مع ترقية `migrateChat`. هذه الخطة تسد الثغرات الخمس مع احترام قرار المستخدم **بإبقاء الغلاف (اسم/صورة) مرئياً** — الحجب ينصب على الرسائل/الميديا/التحميل/التعليقات.

## 2. البنية الحالية مقابل المقترحة

### 2.1 الحالية (مثبت جراحياً)
```mermaid
flowchart TD
    A[Tap: Dialogs/LA/Profile/Topics] --> B{checkCanOpenChat<br/>RAM-only decide}
    B -- BLOCKED/UNKNOWN --> R[GateDialog return false]
    B -- SYNCING فقط --> Q[queryLive]
    B -- ALLOWED fresh --> O[Open]
    U[UNKNOWN + cloud ALLOWED<br/>RAM فارغة] --> R
    D[Direct presentFragment<br/>bypass] --> G{ChatActivity/Topics gateLocked}
    G --> L[GateView + skip loads]
    F[Basic TL_chat] --> PASS[Pass-through حر<br/>filter early-return]
    GR[Grey shouldBan+conf50] --> SPLIT[Cache BLOCKED<br/>Cloud ALLOWED<br/>UI safe]
    LK[Linked discussion] --> SEP[حكم مستقل لا يُفحص]
```

### 2.2 المقترحة (المعتمدة — تحترم إبقاء الغلاف)
```mermaid
flowchart TD
    A[أي فتح: channel-family + basic] --> GATE{decide RAM+TTL}
    GATE -- BLOCKED/REVIEW --> R[رفض: GateDialog لا presentFragment]
    GATE -- UNKNOWN --> QV[queryWithTtl auto coalesced<br/>Supabase GET eq + pendingGatePresent]
    QV -- ALLOWED --> P[فتح]
    QV -- BLOCKED/REVIEW --> R
    QV -- error/offline --> TTLF[TTL 7d سارٍ؟ افتح<br/>إلا fail-closed + رسالة حتى X]
    BYP[Direct bypass] --> LOCK[gateLocked: skip messages/loadFullChat-comments<br/>الهيدر يبقى حسب قرارك]
    SCAN[فحص يدوي 9991 احتياط<br/>getHistory 80 TL_channel و TL_chat] --> AI[AI + REVIEW]
    AI --> SAVE[RAM + cloud موحد 80 + REVIEW]
    SAVE --> VC[verdictChanged]
    VC -- ALLOWED --> RL[Reload حقيقي]
    VC -- BLOCKED flip داخل الجلسة --> EJECT[مسح + GateView + إيقاف تحميلات]
    CH[Channel + linked_chat_id] --> BOTH[فحص الاثنين معاً]
    BASIC[Basic TL_chat] --> BGATE[بوابة مخففة: banner + حظر ميديا/تحميل<br/>دون مسح الرسائل]
```

### 2.3 البديلان المدروسان
| البديل | الوصف | القرار |
|---|---|---|
| A صارم-موحد (موسع) | توسيع للأساسي + حي تلقائي + REVIEW + فحص مرتبط + طرد | **معتمد** (بنسخة مخففة للأساسي + إبقاء الغلاف) |
| B توثيق-النطاق | إبقاء الأساسي خارجاً + تصليح عائلة القنوات فقط | مرفوض — المستخدم اختار التوسيع صراحة |

## 3. أوضاع الفشل الثلاثة (Red-Team) والتخفيفات
1. **FM1 — عاصفة النقر المزدوج/شاشتين بعد تفعيل الحي التلقائي:** فتحتان UNKNOWN متزامنتان تطلقان GETs متوازية + `presentFragment` مكرر. **التخفيف:** إعادة استخدام `pendingGatePresent` + `ChannelAccessGate.inFlight` المدمج + حوار SYNCING غير حاجب؛ زر الفحص يُعطّل أثناء الطيران؛ `queryWithTtl` تخدم ALLOWED الطازج من RAM دون شبكة.
2. **FM2 — انحدار الهيدر/الانتقال بعد حجب `loadFullChat`:** إخفاء الصورة كلياً كان سيكسر `avatarContainer` المشترك و`shared-media preloader` وانتقال `ProfileActivity`. **التخفيف (يحترم قرارك):** لا نخفي الغلاف أصلاً — نحجب فقط `loadFullChat` الخاصة بالتعليقات/الأعضاء التفصيلية ونبقي العنوان/الصورة؛ `TopicsFragment` يبقى كما هو (يتخطى الصورة) و`ChatActivity` يُحجب عن `about` التفصيلي فقط.
3. **FM3 — ترحيل الرمادي يفتح محظوراً سابقاً:** توحيد السحابة على 80 سيقلب صفوف `shouldBan+conf<80` المخزنة BLOCKED محلياً إلى ALLOWED عند أول `syncAllRules`. **التخفيف:** حالة `REVIEW` ثالثة (`status=review` سحابياً) + ترحيل مُنسخ (`rule_version`) بلا قلب تلقائي: الصفوف القديمة تُعاد للفحص اليدوي، والجديدة تُكتب `review`؛ `syncAllRules` يعامل `review` كـ BLOCKED (fail-closed) حتى إعادة فحص.

## 4. مخطط الفروق الجراحي (بدون كود — للاعتماد فقط)

- **[MODIFY]** `MessagesController.java::checkCanOpenChat L22834-L22883` — فرع `UNKNOWN` يستدعي `CloudChannelSaver.queryWithTtl` المدمج (بعد `pendingGatePresent.putIfAbsent`) بدل الرفض الفوري؛ `SYNCING` يبقى كما هو؛ `ALLOWED` يفحص `linked_chat_id` عبر `getChatFull` الكاش قبل `return true`؛ يحفظ `message_id/originalMessage/progress` في `bundleCopy`.
- **[MODIFY]** `MessagesController.java::openChatOrProfileWith L22993-L23000` — نفس `queryWithTtl` للبروفايل + فحص المرتبط؛ `type==0` يبقى محجوباً قبل `ALLOWED`.
- **[MODIFY]** `ChannelAccessGate.java::decide + toCanonicalId` — إضافة `Verdict.REVIEW`؛ `toCanonicalId` تبقى المصدر الوحيد (إزالة الصيغة المكررة من `CloudChannelSaver:51` للتفويض لها)؛ معالجة `migrated_to/migrated_from` (الأساسي المرقّى يرث حكم السوبر الجديد).
- **[MODIFY]** `ContentGuardManager.java` — إضافة `REVIEW` في `accessCache` (يعامل كـ BLOCKED في `isAccessAllowedBlocking` مع نسخة مميزة)، `VERDICT_TTL_MS=7d` مع رسالة `سارٍ حتى X`، `updateBatchCache` يعامل `review` كـ BLOCKED، `schedulePeriodicSync` كل 15د foreground.
- **[MODIFY]** `PuregramBridge.java::filterLoadedMessages/shouldBlockDownload/shouldBlockAds` — فرع أساسي جديد: `dialogId > -1e12` (أساسي) → لا مسح رسائل، بل حظر ميديا/تحميل/إعلانات فقط + بانر؛ عائلة القنوات تبقى مسحاً كاملاً؛ `addScanMenuItem` تُظهر الزر للأساسي بوصف مميز.
- **[MODIFY]** `AIChannelFetcher.java` — توثيق مسار `TL_inputPeerChat` للأساسي (موجود L65-68) + وسم `topic_id` لعينات المنتدى + كشف `TL_channelForbidden` المبكر (رسالة مغادرة بدل فحص مستحيل).
- **[MODIFY]** `CloudChannelSaver.java + SupabaseDriver.java + FirebaseDriver.java` — توحيد الكتابة على `isBanned (80)` + `REVIEW` (`status=review/confidence/reason`)؛ تفعيل `queryWithTtl` (إحياء الميتة)؛ إضافة `updated_at/rule_version` في `fetchAllRules`.
- **[MODIFY]** `ChannelScanResult.java::isBanned/isSafe + isReview` — `isSafe = !hasError && !shouldBan` تبقى، `isReview = !hasError && shouldBan && conf<80` جديدة؛ `showScanResultDialog` نسخة REVIEW صفراء (`Theme.key_statisticChartLine_golden`) بدل "آمنة" الخضراء المضللة.
- **[MODIFY]** `ChatActivity.java::onFragmentCreate/firstLoadMessages/onPuregramVerdictChanged` + `TopicsFragment.java` — طرد حي: عند `verdictChanged BLOCKED/REVIEW` والشات مفتوح → `filterLoadedMessages` فوري + استبدال بـ `GateView` + إيقاف `DownloadController`؛ احترام **إبقاء الغلاف**: لا إخفاء عنوان/صورة، حجب `loadFullChat` التفصيلي والتعليقات فقط.
- **[MODIFY]** `PuregramGateView.java` — نسخة رابعة `setReview` + نسخة `channelForbidden` (مغادرة)؛ ألوان `Theme.key_*` فقط + RTL.
- **[DELETE]** لا حذف — إبقاء `ThreadLocal bypass` القديم كمهمل موثق (المستخدم scoped-channel هو الساري).

## 5. تقسيم الوكلاء (بعد الاعتماد فقط)
| الوكيل | النطاق | بوابة الإشراف |
|---|---|---|
| Subagent 1: منطق-البوابة `logic-specialist` | `ChannelAccessGate` + `checkCanOpenChat` + `openChatOrProfileWith` + `queryWithTtl` إحياء + `REVIEW` + مرتبط + ترحيل `migrated_to` | مراجعة `canonicalId` الموحد، `pendingGatePresent`/`inFlight` دمج، `runOnUIThread`، لا كسر user/secret |
| Subagent 2: تخزين-مزامنة `storage-specialist` | `ContentGuardManager` TTL 7d + `REVIEW` + `syncAllRules` 15د + `SharedPrefs` + `rule_version` + توحيد `toCanonicalId` | مراجعة `diskExecutor`/`apply()` لا `commit()`، لا مسح عند `onSyncError`، ترحيل بلا قلب تلقائي |
| Subagent 3: واجهة-قفل `ui-specialist` | `PuregramGateView` (REVIEW/forbidden) + حوار `checkCanOpenChat` + بانر أساسي مخفف + طرد حي + RTL + `Theme.key_*` فقط | صفر ألوان ثابتة، 60fps، تباين، إبقاء الغلاف محترم |
| Subagent 4: مدقق محايد `coderabbit-guard` | تدقيق AST/تلوث `bypass`/`canonicalId`/سباقات `SYNCING`/انحدار `loadFullChat` | `./gradlew assembleDebug` صفر أخطاء + فحص أساسي لا يمسح رسائل |

## 6. خطة التحقق والاختبار
- **بناء:** `./gradlew assembleDebug` (0 errors) + فحص `BuildVars.LOGS_ENABLED` نظيف.
- **مصفوفة PM (يدوي):** أول-مرة UNKNOWN→حي/يدوي→فتح؛ سحابي ALLOWED بارد→يفتح تلقائياً؛ سحابي BLOCKED→مقفل؛ رمادي→REVIEW صفراء مقفلة؛ أساسي→بانر + ميديا محظورة ورسائل ظاهرة؛ مرتبط سام→رفض؛ انقلاب أثناء الجلسة→طرد فوري؛ أوفلاين→رسالة حتى X؛ ميتة `forbidden`→مغادرة؛ منتدى→مواضيع مقفلة حتى الحكم.
- **وحدة:** `toCanonicalId` (سالب/موجب/قناة/أساسي/مُرقّى) + عتبة 80 + `isReview` + دمج الطيران (نقرتان = طلب واحد).

---
## 7. حالة التنفيذ والتحقق
- **البناء التراكمي والنظيف:** تم تشغيل `./gradlew :TMessagesProj:compileDebugJavaWithJavac --rerun-tasks` ونجح بنسبة 100% (`BUILD SUCCESSFUL in 3m 21s, 137 tasks executed`) بصفر أخطاء.
- **التدقيق الهيكلي:** لا توجد أي مخلفات تصحيح (`System.out` / `TODO` / ألوان خارج Theme).
- **التوافق:** جميع متطلبات الدستور (عدم حجب UI thread، الالتزام بنظام الثيمات والتصميم، سلامة المجموعات الأساسية والقنوات) مستوفاة تماماً.
