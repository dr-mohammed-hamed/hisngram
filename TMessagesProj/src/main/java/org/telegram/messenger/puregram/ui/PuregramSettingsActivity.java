package org.telegram.messenger.puregram.ui;

import android.content.Context;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.ui.Components.LayoutHelper;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.puregram.cloud.CloudSettingsSync;
import org.telegram.messenger.puregram.config.PuregramConfig;
import org.telegram.messenger.puregram.config.PuregramConstants;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeDescription;

import java.util.ArrayList;
import org.telegram.ui.Cells.EditTextSettingsCell;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.RecyclerListView;

public class PuregramSettingsActivity extends BaseFragment {

    private ListAdapter listAdapter;
    private RecyclerListView listView;

    private int aiHeaderRow;
    private int aiProviderRow;
    private int aiApiKeyRow;
    private int aiBaseUrlRow;
    private int aiModelRow;
    private int aiShadowRow;

    private int communityHeaderRow;
    private int communityChannelRow;
    private int communityRepinRow;
    private int communityShadowRow;

    private int cloudHeaderRow;
    private int cloudProviderRow;
    private int cloudUrlRow;
    private int cloudKeyRow;
    private int cloudShadowRow;

    private int saveRow;
    private int syncRow;
    private int infoRow;
    private int rowCount;

    private String currentAiKey = "";
    private String currentAiBaseUrl = "";
    private String currentAiModel = "";
    private String currentCloudUrl = "";
    private String currentCloudKey = "";
    private long lastSyncTime;

    @Override
    public boolean onFragmentCreate() {
        super.onFragmentCreate();
        PuregramConfig cfg = PuregramConfig.getInstance();
        currentAiKey = cfg.getAIApiKey();
        currentAiBaseUrl = cfg.getAIBaseUrl();
        currentAiModel = cfg.getAIModelName();
        currentCloudUrl = cfg.getCloudUrl();
        currentCloudKey = cfg.getCloudKey();

        // Try background fetch from saved messages if empty
        CloudSettingsSync.fetchSettingsFromSavedMessages(currentAccount, found -> {
            if (found && TextUtils.isEmpty(currentAiKey)) {
                currentAiKey = cfg.getAIApiKey();
                currentAiBaseUrl = cfg.getAIBaseUrl();
                currentAiModel = cfg.getAIModelName();
                currentCloudUrl = cfg.getCloudUrl();
                currentCloudKey = cfg.getCloudKey();
                if (listAdapter != null) {
                    listAdapter.notifyDataSetChanged();
                }
            }
        });

        updateRows();
        return true;
    }

    private void updateRows() {
        rowCount = 0;
        aiHeaderRow = rowCount++;
        aiProviderRow = rowCount++;
        aiApiKeyRow = -1;
        aiBaseUrlRow = -1;
        aiModelRow = rowCount++;
        aiShadowRow = rowCount++;

        communityHeaderRow = rowCount++;
        communityChannelRow = rowCount++;
        communityRepinRow = rowCount++;
        communityShadowRow = rowCount++;

        cloudHeaderRow = -1;
        cloudProviderRow = -1;
        cloudUrlRow = -1;
        cloudKeyRow = -1;
        cloudShadowRow = -1;

        saveRow = -1;
        syncRow = -1;
        infoRow = rowCount++;
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("إعدادات حِصن جرام (HisnGram)");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });

        listAdapter = new ListAdapter(context);

        fragmentView = new FrameLayout(context);
        fragmentView.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        FrameLayout frameLayout = (FrameLayout) fragmentView;

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(false);
        listView.setAdapter(listAdapter);
        listView.setOnItemClickListener((view, position) -> {
            if (position == aiProviderRow) {
                showAIProviderDialog();
            } else if (position == aiModelRow) {
                showAIModelDialog();
            } else if (position == communityChannelRow) {
                MessagesController.getInstance(currentAccount).openByUserName(
                    PuregramConstants.DEFAULT_COMMUNITY_CHANNEL_USERNAME,
                    PuregramSettingsActivity.this,
                    1
                );
            } else if (position == communityRepinRow) {
                if (PuregramConfig.getInstance().isCommunityUnpinned(currentAccount)) {
                    org.telegram.messenger.puregram.community.PuregramCommunityManager.getInstance(currentAccount).rePinCommunity();
                    if (listAdapter != null) {
                        listAdapter.notifyDataSetChanged();
                    }
                    if (getParentActivity() != null) {
                        Toast.makeText(getParentActivity(), "تمت إعادة تثبيت قناة المجتمع في رأس المحادثات بنجاح 📌", Toast.LENGTH_SHORT).show();
                    }
                } else {
                    if (getParentActivity() != null) {
                        Toast.makeText(getParentActivity(), "قناة المجتمع مثبتة بالفعل في القمة ✅", Toast.LENGTH_SHORT).show();
                    }
                }
            } else if (position == cloudProviderRow) {
                showCloudProviderDialog();
            } else if (position == saveRow) {
                saveAllSettings();
                Toast.makeText(getParentActivity(), "تم حفظ الإعدادات بنجاح ✅", Toast.LENGTH_SHORT).show();
            } else if (position == syncRow) {
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastSyncTime < 2000) {
                    return;
                }
                lastSyncTime = now;
                saveAllSettings();
                CloudSettingsSync.saveSettingsToSavedMessages(currentAccount);
                Toast.makeText(getParentActivity(), "تمت المزامنة وحفظ نسخة في الرسائل المحفوظة ☁️", Toast.LENGTH_SHORT).show();
            }
        });

        frameLayout.addView(listView);
        return fragmentView;
    }

    private void saveAllSettings() {
        PuregramConfig cfg = PuregramConfig.getInstance();
        cfg.setAIModelName(currentAiModel);
        cfg.setCloudUrl(currentCloudUrl);
    }

    private void showAIProviderDialog() {
        if (getParentActivity() == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
        builder.setTitle("اختر مزود الذكاء الاصطناعي");
        final CharSequence[] items = {
            "المنظومة الخماسية التلقائية (Auto-Failover 5 Providers) [موصى به]",
            "Groq Cloud (Qwen 3.8 / LPU فائق السرعة)",
            "Cerebras Cloud (Qwen 3.8 / استدلال فائق السرعة)",
            "Google Gemini (Gemma 4 / Flash)",
            "OpenRouter (Free Auto Router)",
            "NVIDIA NIM (MiniMax / StepFun / DeepSeek / GLM)",
            "مخصص / OpenAI-Compatible"
        };
        final String[] keys = {
            PuregramConstants.PROVIDER_AUTO_GATEWAY,
            PuregramConstants.PROVIDER_GROQ,
            PuregramConstants.PROVIDER_CEREBRAS,
            PuregramConstants.PROVIDER_GEMINI,
            PuregramConstants.PROVIDER_OPENROUTER,
            PuregramConstants.PROVIDER_NVIDIA_NIM,
            PuregramConstants.PROVIDER_OPENAI_COMPATIBLE
        };

        builder.setItems(items, (dialog, which) -> {
            String selected = keys[which];
            PuregramConfig.getInstance().setAIProvider(selected);
            if (PuregramConstants.PROVIDER_AUTO_GATEWAY.equals(selected)) {
                currentAiModel = "";
            } else if (PuregramConstants.PROVIDER_GROQ.equals(selected)) {
                currentAiModel = PuregramConstants.DEFAULT_GROQ_MODEL;
            } else if (PuregramConstants.PROVIDER_CEREBRAS.equals(selected)) {
                currentAiModel = PuregramConstants.DEFAULT_CEREBRAS_MODEL;
            } else if (PuregramConstants.PROVIDER_GEMINI.equals(selected)) {
                currentAiModel = PuregramConstants.DEFAULT_GEMINI_MODEL;
            } else if (PuregramConstants.PROVIDER_OPENROUTER.equals(selected)) {
                currentAiModel = PuregramConstants.DEFAULT_OPENROUTER_MODEL;
            } else if (PuregramConstants.PROVIDER_NVIDIA_NIM.equals(selected)) {
                currentAiModel = PuregramConstants.DEFAULT_NVIDIA_MODEL;
            }
            PuregramConfig.getInstance().setAIModelName(currentAiModel);
            dialog.dismiss();
            if (listAdapter != null) {
                listAdapter.notifyDataSetChanged();
            }
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(builder.create());
    }

    private void showAIModelDialog() {
        if (getParentActivity() == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
        builder.setTitle("اختر نموذج فحص القنوات");
        final CharSequence[] items = {
            "المنظومة التلقائية الذكية (Auto Dynamic Models) [الافتراضي]",
            "Groq Qwen 3.8 (" + PuregramConstants.DEFAULT_GROQ_MODEL + ") - فائق السرعة LPU",
            "Cerebras Qwen 3.8 (" + PuregramConstants.DEFAULT_CEREBRAS_MODEL + ") - استدلال فائق السرعة",
            "Google Gemma 4 (" + PuregramConstants.DEFAULT_GEMINI_MODEL + ") - موصى به",
            "Google Gemini 2.0 Flash (gemini-2.0-flash)",
            "OpenRouter Free (" + PuregramConstants.DEFAULT_OPENROUTER_MODEL + ") - توجيه مجاني تلقائي",
            "NVIDIA NIM Cascade (MiniMax / StepFun / DeepSeek / GLM)",
            "نموذج مخصص يدوي (Custom Model)..."
        };
        final String[] models = {
            "",
            PuregramConstants.DEFAULT_GROQ_MODEL,
            PuregramConstants.DEFAULT_CEREBRAS_MODEL,
            PuregramConstants.DEFAULT_GEMINI_MODEL,
            "gemini-2.0-flash",
            PuregramConstants.DEFAULT_OPENROUTER_MODEL,
            PuregramConstants.DEFAULT_NVIDIA_MODEL,
            "custom"
        };
        final String[] providers = {
            PuregramConstants.PROVIDER_AUTO_GATEWAY,
            PuregramConstants.PROVIDER_GROQ,
            PuregramConstants.PROVIDER_CEREBRAS,
            PuregramConstants.PROVIDER_GEMINI,
            PuregramConstants.PROVIDER_GEMINI,
            PuregramConstants.PROVIDER_OPENROUTER,
            PuregramConstants.PROVIDER_NVIDIA_NIM,
            null
        };

        builder.setItems(items, (dialog, which) -> {
            dialog.dismiss();
            if ("custom".equals(models[which])) {
                showCustomModelInputDialog();
            } else {
                currentAiModel = models[which];
                PuregramConfig.getInstance().setAIModelName(currentAiModel);
                if (providers[which] != null) {
                    PuregramConfig.getInstance().setAIProvider(providers[which]);
                }
                if (listAdapter != null) {
                    listAdapter.notifyDataSetChanged();
                }
            }
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(builder.create());
    }

    private void showCustomModelInputDialog() {
        if (getParentActivity() == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
        builder.setTitle("أدخل اسم النموذج المخصص");

        final EditText input = new EditText(getParentActivity());
        input.setText(currentAiModel);
        input.setHint("مثال: qwen/qwen3.8-27b أو gemma-4-26b-a4b-it");
        input.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, getResourceProvider()));
        input.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, getResourceProvider()));
        input.setTextSize(16);

        FrameLayout container = new FrameLayout(getParentActivity());
        int gravity = (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP;
        container.addView(input, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, gravity, 24, 8, 24, 8));
        builder.setView(container);

        builder.setPositiveButton("تعيين", (dialog, which) -> {
            currentAiModel = input.getText().toString().trim();
            if (!TextUtils.isEmpty(currentAiModel)) {
                PuregramConfig.getInstance().setAIModelName(currentAiModel);
                if (currentAiModel.contains("qwen") || currentAiModel.contains("llama")) {
                    PuregramConfig.getInstance().setAIProvider(PuregramConstants.PROVIDER_GROQ);
                } else if (currentAiModel.contains("gemini") || currentAiModel.contains("gemma")) {
                    PuregramConfig.getInstance().setAIProvider(PuregramConstants.PROVIDER_GEMINI);
                } else if (currentAiModel.contains("cerebras")) {
                    PuregramConfig.getInstance().setAIProvider(PuregramConstants.PROVIDER_CEREBRAS);
                } else if (currentAiModel.contains("openrouter")) {
                    PuregramConfig.getInstance().setAIProvider(PuregramConstants.PROVIDER_OPENROUTER);
                } else if (currentAiModel.contains("nvidia") || currentAiModel.contains("minimax")) {
                    PuregramConfig.getInstance().setAIProvider(PuregramConstants.PROVIDER_NVIDIA_NIM);
                }
                if (listAdapter != null) {
                    listAdapter.notifyDataSetChanged();
                }
            }
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(builder.create());
    }

    private void showCloudProviderDialog() {
        if (getParentActivity() == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
        builder.setTitle("اختر مزود التخزين السحابي");
        final CharSequence[] items = {
            PuregramConstants.CLOUD_CLOUDFLARE + " (خادم Cloudflare Workers + D1 السريع)",
            PuregramConstants.CLOUD_SUPABASE + " (قاعدة بيانات سحابية - احتياطي)",
            PuregramConstants.CLOUD_FIREBASE + " (Google Firebase REST)",
            PuregramConstants.CLOUD_CUSTOM_HTTP + " (خادم ويب خاص / Custom API)"
        };
        final String[] keys = {
            PuregramConstants.CLOUD_CLOUDFLARE,
            PuregramConstants.CLOUD_SUPABASE,
            PuregramConstants.CLOUD_FIREBASE,
            PuregramConstants.CLOUD_CUSTOM_HTTP
        };

        builder.setItems(items, (dialog, which) -> {
            PuregramConfig.getInstance().setCloudProvider(keys[which]);
            currentCloudUrl = PuregramConfig.getInstance().getCloudUrl();
            currentCloudKey = PuregramConfig.getInstance().getCloudKey();
            dialog.dismiss();
            if (listAdapter != null) {
                listAdapter.notifyDataSetChanged();
            }
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(builder.create());
    }

    private class ListAdapter extends RecyclerListView.SelectionAdapter {
        private final Context mContext;

        public ListAdapter(Context context) {
            mContext = context;
        }

        @Override
        public int getItemCount() {
            return rowCount;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int pos = holder.getAdapterPosition();
            return pos == aiProviderRow || pos == aiModelRow || pos == communityChannelRow || pos == communityRepinRow || pos == cloudProviderRow || pos == saveRow || pos == syncRow;
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            View view;
            switch (viewType) {
                case 1:
                    view = new HeaderCell(mContext);
                    view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
                    break;
                case 2:
                    view = new TextSettingsCell(mContext);
                    view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
                    break;
                case 3:
                    view = new EditTextSettingsCell(mContext);
                    view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
                    break;
                case 4:
                    view = new ShadowSectionCell(mContext);
                    break;
                case 5:
                default:
                    view = new TextInfoPrivacyCell(mContext);
                    break;
            }
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            switch (holder.getItemViewType()) {
                case 1: {
                    HeaderCell cell = (HeaderCell) holder.itemView;
                    if (position == aiHeaderRow) {
                        cell.setText("منظومة الذكاء الاصطناعي (AI Engine)");
                    } else if (position == communityHeaderRow) {
                        cell.setText("مجتمع منظومة حصن والدعم");
                    } else if (position == cloudHeaderRow) {
                        cell.setText("منظومة السحابة والقواعد (Cloud Storage)");
                    }
                    break;
                }
                case 2: {
                    TextSettingsCell cell = (TextSettingsCell) holder.itemView;
                    if (position == aiProviderRow) {
                        String provider = PuregramConfig.getInstance().getAIProvider();
                        String providerDisplay = PuregramConstants.PROVIDER_AUTO_GATEWAY.equals(provider) ? "المنظومة التلقائية (Auto-Failover)" : provider;
                        cell.setTextAndValue("مزود الذكاء الاصطناعي", providerDisplay, true);
                    } else if (position == aiModelRow) {
                        String provider = PuregramConfig.getInstance().getAIProvider();
                        String current = PuregramConfig.getInstance().getAIModelName();
                        String modelDisplay;
                        if (TextUtils.isEmpty(current) || PuregramConstants.PROVIDER_AUTO_GATEWAY.equals(provider)) {
                            modelDisplay = "المنظومة التلقائية الذكية (Auto Dynamic)";
                        } else {
                            modelDisplay = current;
                        }
                        cell.setTextAndValue("نموذج فحص القنوات", modelDisplay, false);
                    } else if (position == communityChannelRow) {
                        cell.setTextAndValue("قناة منظومة حصن الرسمية", "@" + PuregramConstants.DEFAULT_COMMUNITY_CHANNEL_USERNAME, true);
                    } else if (position == communityRepinRow) {
                        boolean isUnpinned = PuregramConfig.getInstance().isCommunityUnpinned(currentAccount);
                        cell.setTextAndValue("تثبيت القناة في الواجهة", isUnpinned ? "غير مثبتة (اضغط للتثبيت)" : "مثبتة في القمة دائماً ✅", false);
                    } else if (position == cloudProviderRow) {
                        cell.setTextAndValue("مزود الخدمة السحابية", PuregramConfig.getInstance().getCloudProvider(), true);
                    } else if (position == saveRow) {
                        cell.setTextAndValue("💾 حفظ الإعدادات محلياً", "", true);
                    } else if (position == syncRow) {
                        cell.setTextAndValue("☁️ مزامنة مع الرسائل المحفوظة", "", false);
                    }
                    break;
                }
                case 3: {
                    EditTextSettingsCell cell = (EditTextSettingsCell) holder.itemView;
                    TextWatcher oldWatcher = (TextWatcher) cell.getTag();
                    if (oldWatcher != null) {
                        cell.getTextView().removeTextChangedListener(oldWatcher);
                    }
                    TextWatcher newWatcher = null;
                    if (position == cloudUrlRow) {
                        cell.setText(currentCloudUrl, true);
                        cell.getTextView().setHint("رابط خادم السحابة (Workers / Supabase)");
                        newWatcher = new TextWatcher() {
                            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                            @Override public void afterTextChanged(Editable s) { currentCloudUrl = s.toString(); }
                        };
                    }
                    if (newWatcher != null) {
                        cell.getTextView().addTextChangedListener(newWatcher);
                    }
                    cell.setTag(newWatcher);
                    break;
                }
                case 5: {
                    TextInfoPrivacyCell cell = (TextInfoPrivacyCell) holder.itemView;
                    if (position == infoRow) {
                        cell.setText("مفاتيح الـ API مؤمنة ومشفرة تماماً داخل النظام ومحمية من الظهور على الشاشة. يدعم التطبيق التبديل التلقائي (Auto-Failover) السلس بين النماذج لضمان استمرارية فحص القنوات دون توقف.");
                    }
                    break;
                }
            }
        }

        @Override
        public int getItemViewType(int position) {
            if (position == aiHeaderRow || position == communityHeaderRow || position == cloudHeaderRow) {
                return 1;
            } else if (position == aiProviderRow || position == aiModelRow || position == communityChannelRow || position == cloudProviderRow || position == saveRow || position == syncRow) {
                return 2;
            } else if (position == cloudUrlRow) {
                return 3;
            } else if (position == aiShadowRow || position == communityShadowRow || position == cloudShadowRow) {
                return 4;
            }
            return 5;
        }
    }

    @Override
    public ArrayList<ThemeDescription> getThemeDescriptions() {
        ArrayList<ThemeDescription> themeDescriptions = new ArrayList<>();

        themeDescriptions.add(new ThemeDescription(listView, ThemeDescription.FLAG_CELLBACKGROUNDCOLOR, new Class[]{HeaderCell.class, TextSettingsCell.class, EditTextSettingsCell.class}, null, null, null, Theme.key_windowBackgroundWhite));
        themeDescriptions.add(new ThemeDescription(fragmentView, ThemeDescription.FLAG_BACKGROUND, null, null, null, null, Theme.key_windowBackgroundGray));

        themeDescriptions.add(new ThemeDescription(actionBar, ThemeDescription.FLAG_BACKGROUND, null, null, null, null, Theme.key_actionBarDefault));
        themeDescriptions.add(new ThemeDescription(listView, ThemeDescription.FLAG_LISTGLOWCOLOR, null, null, null, null, Theme.key_actionBarDefault));
        themeDescriptions.add(new ThemeDescription(actionBar, ThemeDescription.FLAG_AB_ITEMSCOLOR, null, null, null, null, Theme.key_actionBarDefaultIcon));
        themeDescriptions.add(new ThemeDescription(actionBar, ThemeDescription.FLAG_AB_TITLECOLOR, null, null, null, null, Theme.key_actionBarDefaultTitle));
        themeDescriptions.add(new ThemeDescription(actionBar, ThemeDescription.FLAG_AB_SELECTORCOLOR, null, null, null, null, Theme.key_actionBarDefaultSelector));

        themeDescriptions.add(new ThemeDescription(listView, ThemeDescription.FLAG_SELECTOR, null, null, null, null, Theme.key_listSelector));

        themeDescriptions.add(new ThemeDescription(listView, 0, new Class[]{View.class}, Theme.dividerPaint, null, null, Theme.key_divider));

        themeDescriptions.add(new ThemeDescription(listView, ThemeDescription.FLAG_BACKGROUNDFILTER, new Class[]{ShadowSectionCell.class}, null, null, null, Theme.key_windowBackgroundGrayShadow));

        themeDescriptions.add(new ThemeDescription(listView, 0, new Class[]{HeaderCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlueHeader));

        themeDescriptions.add(new ThemeDescription(listView, 0, new Class[]{TextSettingsCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlackText));
        themeDescriptions.add(new ThemeDescription(listView, 0, new Class[]{TextSettingsCell.class}, new String[]{"valueTextView"}, null, null, null, Theme.key_windowBackgroundWhiteValueText));

        themeDescriptions.add(new ThemeDescription(listView, ThemeDescription.FLAG_TEXTCOLOR, new Class[]{EditTextSettingsCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlackText));
        themeDescriptions.add(new ThemeDescription(listView, ThemeDescription.FLAG_HINTTEXTCOLOR, new Class[]{EditTextSettingsCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteHintText));

        themeDescriptions.add(new ThemeDescription(listView, 0, new Class[]{TextInfoPrivacyCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteGrayText4));

        return themeDescriptions;
    }
}
