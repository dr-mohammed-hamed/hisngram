# خطة التنفيذ الرئيسية: بوابة فتح القنوات/الجروبات قبل تحقق AI (Pre-Open Gate)
> ArtifactMetadata: {RequestFeedback: true, UserFacing: true}
> الحالة: **بانتظار اعتماد المستخدم — لم يُكتب أي كود تنفيذي بعد (Zero-Code Lock)**
> قرارات المستخدم (المقابلة): الحجب **صارم كامل (لا اسم/لا صورة/لا وصف قبل الحكم)** | الفحص **يدوي فقط (لا فحص تلقائي)** | النطاق **قنوات + جروبات** | الأوفلاين **fail-closed + TTL + السحابة مصدر الحقيقة**

## 1. الملخص التنفيذي وقيمة العمل (PM)
التحقيق الجراحي أثبت أن النظام الحالي **يفتح القناة أولاً ثم يُفرّغ الرسائل لاحقاً**: لا توجد بوابة `pre-open` (`checkCanOpenChat` يفحص `restriction_reason` فقط)، ودالة `queryFromCloud/queryChannel` مكتوبة لكن **صفر مستدعٍ لها** — الأحكام الثلاثة (أول مرة UNKNOWN / مفتوحة ALLOWED / مغلقة BLOCKED) تُحسم فقط من لقطة `syncAllRules` لحظة الإقلاع، بينما الغلاف (الاسم + الصورة + الوصف `about` + الأعضاء + المثبت) يظل مرئياً دائماً.
هذه الخطة تحقق الشرط حرفياً — **لا يصل المستخدم لأي شيء من القناة حتى يتأكد AI أنها نظيفة وجاهزة** — عبر: (أ) رفض متزامن سريع في `checkCanOpenChat` لكل المحظور/المجهول، (ب) وضع مقفل دفاعي داخل `ChatActivity/TopicsFragment` يغطي عشرات مسارات `presentFragment(new ChatActivity)` المباشرة التي تتجاوز الفحص، (ج) استعلام سحابي حي عند الفتح مع كاش TTL + `fail-closed`، (د) شاشة قفل كاملة بـ `Theme.key_*` و RTL مع زر فحص يدوي فقط (حسب قرار المستخدم: لا تلقائي).

## 2. البنية الحالية مقابل الحل المقترح

### 2.1 الحالية (تفتح ثم تُفرّغ — غير محققة للشرط)
```mermaid
flowchart TD
    A[DialogsActivity.onItemClick L8101<br/>+ 40 مسار presentFragment مباشر<br/>deep-links, Topics, Profile] --> B{checkCanOpenChat L22749<br/>restriction_reason فقط}
    B -- true --> C[ChatActivity.onFragmentCreate L2667<br/>هيدر + Avatar + Title + loadFullChat about<br/>مرئية فوراً]
    C --> D[loadMessages getHistory]
    D --> E[processLoadedMessages L11932<br/>filterLoadedMessages يمسح messages فقط]
    E --> F[users/chats/chatFull/pinned<br/>تتسرب دائماً]
    G[syncAllRules مرة عند الإقلاع<br/>ContentGuardManager ctor L42] --> H[(RAM + SharedPrefs)]
    H --> E
    I[queryFromCloud L61<br/>queryChannel Supabase L110<br/>DEAD CODE صفر callers] -.-> E
    J[زر فحص يدوي 9991] --> K[getHistory 80 + bypass ThreadLocal<br/>AI ثم saveToCloud]
```

### 2.2 المقترحة (هجين: رفض متزامن + قفل دفاعي + سحابة حية — المعتمدة)
```mermaid
flowchart TD
    A[أي مسار فتح] --> GATE{ChannelAccessGate.decide<br/>RAM + TTL}
    GATE -- BLOCKED سريع --> R[رفض فوري: حوار مقفل<br/>لا presentFragment<br/>checkCanOpenChat=false]
    GATE -- UNKNOWN سريع fail-closed --> R
    GATE -- ALLOWED سريع + TTL ساري --> P[فتح طبيعي]
    BYPASS[مسارات تتجاوز checkCanOpenChat<br/>ChatActivity.of, deep-link] --> LOCK[ChatActivity.onFragmentCreate حارس<br/>+ TopicsFragment<br/>وضع مقفل: GateView fullscreen<br/>skip loadMessages/loadFullChat/avatar/pinned/media]
    LOCK -- زر افحص يدوياً --> S[PuregramScanUIHelper.startScan<br/>يدوي فقط]
    S --> V[AI + saveToCloud<br/>updateCache + إشعار verdict-changed]
    V --> RL[إعادة تحميل حقيقية<br/>loadMessages + loadFullChat]
    CLOUD[CloudChannelSaver.queryWithTtl<br/>coalesced per-canonicalId<br/>Supabase GET eq] --> GATE
    CLOUD -- offline/غير مهيأ --> TTLF[كاش TTL 7 أيام<br/>ثم fail-closed]
```

### 2.3 البدائل المدروسة والمرفوضة
| البديل | الوصف | القرار |
|---|---|---|
| A مركزي خالص في `checkCanOpenChat` فقط | رفض متزامن لكل الـ 40 مساراً | مرفوض جزئياً — عشرات `presentFragment(new ChatActivity)` (مثبتة: `ChatActivity.of`, deep-links `LaunchActivity:4034/4445/4767`, `TopicsFragment:3594`) تتجاوزه أصلاً؛ والاستعلام السحابي async لا يصلح مع `boolean` متزامن |
| B قفل داخل `ChatActivity` فقط | GateView دون لمس `checkCanOpenChat` | مرفوض جزئياً — يترك وميض الغلاف (title/avatar/about تُبنى قبل الحارس) ويكسر زر الرجوع/الـ back-stack المتوقع من الرفض المبكر |
| **C هجين (المعتمد)** | رفض سريع في `checkCanOpenChat` + قفل دفاعي في `ChatActivity/TopicsFragment` + سحابة حية + دفاع أخير في `filterLoadedMessages` | **مقبول** — يغطي كل المسارات، يحقق الحجب الصارم، يحترم قرار (يدوي فقط) و (fail-closed+TTL) |

## 3. أوضاع الفشل الثلاثة (Red-Team) والتخفيفات
1. **FM1 — سباق النقر المزدوج/شاشتين + Bypass عابر للقنوات:** فتحتان متزامنتان لنفس/قناتين مختلفتين تُطلقان استعلامين سحابيين وفحصين AI مع `ThreadLocal bypass` (يثبت في `AIChannelFetcher:188/235`) الذي قد لا ينتشر لخيوط `FileLoader` أو يتسرب لقناة أخرى. **التخفيف:** خريطة طيران `ConcurrentHashMap<canonicalId, InFlight>` تدمج الاستعلامات المتزامنة + `CountDownLatch`/callback مشترك؛ استبدال `ThreadLocal` بخريطة `bypassExpiry<channelId, deadline>` بحد 60s؛ `registerScanningChannel` يمنع الفحص المزدوج + زر الفحص يُعطّل أثناء الطيران.
2. **FM2 — انقلاب الحكم أثناء الجلسة (ALLOWED→BLOCKED من لوحة الإدارة) والمستخدم بالداخل:** الرسائل معروضة فعلاً في الذاكرة. **التخفيف:** ترقيم نسخ القواعد (`rule_version/updated_at` من Supabase) + حدث `NotificationCenter.verdictChanged` يجبر إعادة `decide` وإذا انقلب → `filterLoadedMessages` فوري + استبدال الشاشة بـ GateView + إيقاف التحميلات (`DownloadController`)؛ `syncAllRules` دوري خفيف (كل 15 دقيقة foreground) وليس عند الإقلاع فقط.
3. **FM3 — أوفلاين/سحابة غير مهيأة/انقسام الهوية:** بلا شبكة الكل سيُحجب (قرار fail-closed) فيُتهم التطبيق بالتعطل؛ و `toCanonicalDialogId` (ثلاثة تطبيقات متباينة: `PuregramBridge:27` مقابل `CloudChannelSaver:48` مقابل fallback `±1e12` في `ContentGuardManager:111-122`) قد يمنح الجروب `-12345` والقناة `-100..12345` حكمين متعاكسين؛ والمنطقة الرمادية (`shouldBan=true, conf 50` تُخزّن BLOCKED لكن الحوار يقول آمنة). **التخفيف:** سياسة أوفلاين معلنة: كاش TTL (7 أيام، يُضبط) + نص عربي واضح "لا اتصال — الحكم السابق سارٍ حتى X"؛ توحيد `canonicalId` في دالة واحدة + اختبار وحدة للتحويلين؛ توحيد عتبة الثقة (80) في `isSafe/isBanned` معاً؛ زر "إعادة تحميل القناة" يستدعي `loadMessages+loadFullChat` حقيقياً لا `finishFragment` فقط.

## 4. مخطط الفروقات الجراحية (Surgical File Diff Blueprint)
> لا كود هنا — رموز ومواضع دقيقة للمنفذين بعد الاعتماد. النطاق قنوات+جروبات (`ChatObject.isChannel` يشمل الميغا جروب؛ `isChannelAndNotMegaGroup` للبث فقط — لن نستخدمه).

- **[NEW]** `puregram/guard/ChannelAccessGate.java` — صنف نهائي واحد:
  - `decide(long canonicalId, String username) -> Verdict {ALLOWED, BLOCKED, UNKNOWN, SYNCING}` من RAM + طابع TTL؛ `isChatInScope(TLRPC.Chat)` = `ChatObject.isChannel(chat)` (يغطي الجروبات والقنوات).
  - `queryLive(canonicalId, username, cb)` فوق `CloudChannelSaver.queryFromCloud` الموجودة مع دمج الطيران ومنع التكرار؛ `SUPPORTED` فقط للحالات الصارمة.
  - `toCanonicalId` موحدة (تنقل منطق `PuregramBridge:27-34` إلى هنا وتهجر البقية).
- **[NEW]** `puregram/ui/PuregramGateView.java` — `FrameLayout` ملء الشاشة: أيقونة قفل + نص عربي (3 حالات: مجهولة/محظورة/أوفلاين مع TTL) + زر "افحص القناة يدوياً" (يستدعي `startScan` فقط — لا تلقائي) + زر رجوع؛ ألوان حصراً `Theme.key_*` (`key_chat_serviceText`, `key_dialogTextBlack`, `key_text_RedBold`, `key_statisticChartLine_golden`)؛ RTL parity؛ 60fps بلا ظلال ثقيلة.
- **[MODIFY]** `MessagesController.java::checkCanOpenChat(Bundle,BaseFragment,MessageObject,Progress) L22749-L22858` — بعد فحص `restriction_reason` وقبل `return true`: إذا `chat != null && ChannelAccessGate.isChatInScope(chat)` → `decide`؛ `BLOCKED/UNKNOWN` (fail-closed) → اعرض حوار القفل (مع زر الفحص اليدوي) وارجع `false`. `ALLOWED+TTL ساري` → `true`. `SYNCING` → حوار انتظار غير حاجب للخيط مع callback يعيد `presentFragment` عند الوصول (مع `pendingGate<dialogId>` لمنع التكرار). يحفظ توافق `message_id/originalMessage/progress` (يُمرر الـ Bundle الأصلي عند إعادة العرض).
- **[MODIFY]** `ChatActivity.java::onFragmentCreate L2667-2760` — أول حارس بعد حل `currentChat`: إذا `inScope && decide != ALLOWED` → ادخل `gateLockedMode=true`: تخطَّ `startShortPoll/firstLoadMessages/loadFullChat`، اعرض `PuregramGateView` بدل محتوى الشات، اشترك في `verdictChanged` للفتح التلقائي بعد الفحص اليدوي الناجح (مع `loadMessages+loadFullChat` حقيقية). يغطي كل مسارات `ChatActivity.of` والـ deep-links التي لا تمر بـ `checkCanOpenChat` (مثبتة في `LaunchActivity:4034/4445/4767/5104/5374`, `DialogsActivity:5235/13238`, `TopicsFragment:3594`).
- **[MODIFY]** `TopicsFragment.java` (المسار البديل للمنتديات: `getTopicsOrChat`, `onFragmentCreate ~L333/363`, `avatarContainer L2556`) — نفس الحارس والقفل قبل `loadFullChat L2697`.
- **[MODIFY]** `ContentGuardManager.java L19-225` — إضافة `verdictTimestamp<id,time>` + `TTL=7d` + `isFresh()`؛ حدث `verdictChanged` عبر `NotificationCenter`؛ استبدال `ThreadLocal bypassMode L26-27` بخريطة لكل قناة `bypassExpiryMap`؛ توحيد `toCanonicalDialogId` بالتفويض لـ `ChannelAccessGate` (إبقاء التوقيع متوافقاً)؛ `updateCacheAfterScan` تختم الوقت والمصدر (محلي/سحابي)؛ `onSyncError` لا تمسح الكاش (السحابة تتجاوز المحلي فقط عند النجاح).
- **[MODIFY]** `CloudChannelSaver.java L61-81` — إضافة `queryWithTtl(canonicalId, username, cb)`: كاش جديد + دمج طيران، تستدعي `queryChannel` الحالية (`SupabaseDriver:110-156` نمط `GET ?channel_id=eq.`)؛ إضافة عمود `updated_at/rule_version` في `fetchAllRules` للمقارنة؛ معالجة `!isConfigured` برسالة تهيئة صريحة (تُظهر "السحابة غير مهيأة — وضع fail-closed").
- **[KEEP - دفاع أخير]** `PuregramBridge.filterLoadedMessages L37-63` (المستدعاة في `MessagesController:11932`) + `shouldBlockDownload` (`FileLoader:823`, `DownloadController:610`) + `shouldBlockAds` (`MessagesController:21617`) — تبقى كشبكة أمان إذا تسرب أي مسار، دون تغيير سلوكها.
- **[MODIFY - إصلاح مصاحب]** `PuregramScanUIHelper.java::showScanResultDialog L177-208` — توحيد العتبة مع `ChannelScanResult L27-33` (`isBanned/isSafe` على 80 معاً)؛ زر "إعادة تحميل القناة" يستدعي `loadMessages(dialog_id)+loadFullChat(force)` بدل `dialogMessage.remove+finishFragment`؛ نص PM واضح للمنطقة الرمادية.
- **[KEEP]** الفحص اليدوي فقط (`MENU_SCAN_CHANNEL_ID=9991`, `addScanMenuItem ChatActivity:4301`, `onMenuItemClick:3691`, `AIChannelFetcher limit 80`, `downloadPhotosSafely bypass`) — لا فحص تلقائي عند الفتح التزاماً بقرار المستخدم.
- **[OUT OF SCOPE]** المحادثات الفردية/المشفرة (`user_id/enc_id`) — خارج النطاق (قنوات+جروبات فقط)؛ `messages.search` المحلي و `getParticipants` — لا تُلمس.

## 5. تقسيم الوكلاء الفرعيين (بعد الاعتماد فقط)

| الوكيل | النوع/الاسم | المسؤولية | بوابة الإشراف |
|---|---|---|---|
| Subagent 1: بوابة المنطق | `logic-specialist` | إنشاء `ChannelAccessGate` + ربط `checkCanOpenChat L22749` + `queryWithTtl` المدمج + `verdictChanged` + إصلاح `isSafe/isBanned` | مراجعة `canonicalId` الموحد، تغطية `message_id/progress`، `runOnUIThread`، لا كسر لمسارات user/secret |
| Subagent 2: القفل الدفاعي | `logic-specialist` | حارس `ChatActivity.onFragmentCreate L2667` + `TopicsFragment` + تخطي `shortPoll/loadFullChat` في الوضع المقفل + إعادة التحميل الحقيقية | مراجعة كل `presentFragment(new ChatActivity)` المباشرة، الـ back-stack، عدم وميض الغلاف |
| Subagent 3: واجهة القفل | `ui-specialist` | بناء `PuregramGateView` + حوار `checkCanOpenChat` + RTL + `Theme.key_*` فقط + نصوص عربية للحالات الثلاث | مراجعة صفر ألوان ثابتة، 60fps، تباين، أحجام `dp`، `LinkMovementMethod` |
| Subagent 4: التخزين والـ TTL | `storage-specialist` | طوابع `verdictTimestamp` + TTL في `SharedPrefs puregram_content_cache` + `syncAllRules` الدوري + `updated_at` | مراجعة `diskExecutor`/`storageQueue`، `apply()` لا `commit()`، لا مسح عند `onSyncError` |
| Subagent 5: مدقق محايد | `coderabbit-guard` | تدقيق أمني + تزامن + تحليل ثابت، تشغيل التجميع واللنت | 0 أخطاء، لا RPC زائد، لا تسرب `about/avatar/pinned` قبل الحكم |

تسلسل الإشراف: Subagent1 → مراجعة القائد (فحص يدوي + تجميع) → Subagent2 → مراجعة → Subagent3 → مراجعة → Subagent4 → مراجعة → Subagent5 (تدقيق نهائي). صلاحيات الوكلاء بعد الاعتماد: `{enable_write_tools: true, enable_subagent_tools: true, enable_mcp_tools: true}`.

## 6. خطة التحقق والاختبار
1. **التجميع واللنت:** `./gradlew :TMessagesProj:assembleDebug` — صفر أخطاء (القائد يشغله بنفسه بعد كل وكيل).
2. **اختبار الحالات الثلاث (يدوي PM):** (أ) قناة جديدة تماماً → يجب: رفض/قفل كامل بلا اسم ولا صورة ولا وصف + زر فحص يدوي فقط؛ (ب) قناة `status=allowed` في Supabase → فتح طبيعي فوري؛ (ج) قناة `status=blocked` → قفل كامل بنص "تخالف سياسات التطبيق" + لا رسائل ولا وسائط ولا إعلانات؛ (د) اقلب الحكم في Supabase أثناء الجلسة → يجب الطرد/القفل التلقائي.
3. **اختبار الالتفاف:** افتح عبر بحث/مشاركة/رابط `t.me`/`TopicsFragment`/مثبت/وسائط مشتركة/ملف شخصي → يجب نفس القفل (لا مسار يتجاوز). تحقق خصوصاً من `about` و `avatar` و `pinned` و `SharedMedia` — يجب أن تبقى مخفية قبل ALLOWED.
4. **اختبار الأوفلاين:** افصل الشبكة + قناة مجهولة → قفل مع نص TTL؛ قناة مسموحة بكاش جديد → تُفتح؛ بكاش منتهٍ (>7d) → تُقفل fail-closed. سحابة غير مهيأة → رسالة تهيئة صريحة لا تعطل.
5. **اختبار السباق:** نقرة مزدوجة سريعة على قناة + فتح شاشتين → استعلام سحابي واحد (يدمج) وفحص واحد؛ إلغاء الفحص → يبقى القفل ولا يعلق الـ dialog (watchdog 60s).
6. **الأداء:** البوابة السريعة O(1) من RAM؛ لا استعلام سحابي متزامن على خيط UI؛ لا `debounce` جديد؛ `fetchAllRules` الكامل يبقى عند الإقلاع + دوري خفيف.

## 7. الأدلة المرجعية (قراءة فقط، تم التحقق)
- الرفض الحالي (لا يعرف الحارس): `MessagesController.java:L22749-L22858`؛ الدخول المباشر: `DialogsActivity.java:L8101-L8107`؛ الإنشاء: `ChatActivity.java:L2667-L2760`.
- الفلترة اللاحقة (غير كافية): `MessagesController.java:L11932` → `PuregramBridge.java:L37-L63`؛ القفل الجزئي الحالي: `ChatActivity.java:L32626-L32632` → `PuregramScanUIHelper.java:L210-L241`.
- الكاش والمصدر الوحيد: `ContentGuardManager.java:L42-L61 ctor sync` + `L102-L159 decide` + `L161-L177 update`؛ السحابة الميتة: `CloudChannelSaver.java:L61-L70 queryFromCloud` بلا مستدعين + `SupabaseDriver.java:L110-L156 queryChannel` + `L158-L228 fetchAllRules`.
- الفحص اليدوي: `PuregramBridge.java:L99-L111` + `ChatActivity.java:L3691+L4301` + `AIChannelFetcher.java:L45-L97+L184-L237` + `ChannelScanResult.java:L27-L33` (انقسام العتبة).
- مسارات التجاوز المثبتة: `LaunchActivity:4034/4445/4767/5104/5374/5835`, `DialogsActivity:5235/13076/13238`, `ChatActivity.of` ×~20, `TopicsFragment:3594`.
- ground truth خارجي: PostgREST `?channel_id=eq.<id>&select=status,ban_reason` (مستخدم صحيح في `SupabaseDriver:121`)؛ نمط offline-first + `stale-while-revalidate` للكاش مع `fail-closed` الأمني.

## 8. نتائج التنفيذ والتدقيق (بعد الاعتماد — منفذ فعلياً)
- **البناء:** `:TMessagesProj:compileDebugJavaWithJavac` — صفر أخطاء (تحذيرات قديمة فقط: source/target 8 و deprecation/unchecked).
- **إصلاحات P0 من التدقيق المحايد:** (1) `PuregramBridge.filterLoadedMessages/shouldBlockDownload/shouldBlockAds` كانت تجبر `isChannel=true` فتمسح رسائل الجروبات الأساسية — أُصلح بفحص النطاق `dialogId > -1e12 → return` (الجروبات الأساسية خارج النطاق)؛ (2) `openChatOrProfileWith type==0` كان يفتح `ProfileActivity` (about/avatar/أعضاء) بلا بوابة — أُضيفت بوابة `ChannelAccessGate` بنفس سياسة `checkCanOpenChat`؛ (3) أسطح الستوري (`PeerStoriesView/StoryViewer`) — قيد معروف خارج النطاق: مشاهدة الستوري من الدرج لا تمر بالبوابة (إعادة النشر نحو شات تخضع لقفل `ChatActivity`)، تُوثق كاستثناء تصميمي حتى تُبنى بوابة ستوري مستقلة.
- **المتبقي الاختياري (P1/P2):** watchdog لخريطة `inFlight`، إرفاق re-present للنقرة الثانية، فحص `isFinishing` قبل `presentFragment`، إزالة المسار الميت `setBypassMode` العام — تُنفذ عند الحاجة دون كسر السلوك الحالي.
