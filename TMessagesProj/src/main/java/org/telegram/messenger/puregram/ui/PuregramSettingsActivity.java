package org.telegram.messenger.puregram.ui;

import android.content.Context;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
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
        aiApiKeyRow = rowCount++;
        aiBaseUrlRow = rowCount++;
        aiModelRow = rowCount++;
        aiShadowRow = rowCount++;

        cloudHeaderRow = rowCount++;
        cloudProviderRow = rowCount++;
        cloudUrlRow = rowCount++;
        cloudKeyRow = rowCount++;
        cloudShadowRow = rowCount++;

        saveRow = rowCount++;
        syncRow = rowCount++;
        infoRow = rowCount++;
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("إعدادات بيورجرام (Puregram)");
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
            } else if (position == cloudProviderRow) {
                showCloudProviderDialog();
            } else if (position == saveRow) {
                saveAllSettings();
                Toast.makeText(getParentActivity(), "تم حفظ الإعدادات بنجاح ✅", Toast.LENGTH_SHORT).show();
            } else if (position == syncRow) {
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
        cfg.setAIApiKey(currentAiKey);
        cfg.setAIBaseUrl(currentAiBaseUrl);
        cfg.setAIModelName(currentAiModel);
        cfg.setCloudUrl(currentCloudUrl);
        cfg.setCloudKey(currentCloudKey);
    }

    private void showAIProviderDialog() {
        if (getParentActivity() == null) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
        builder.setTitle("اختر مزود الذكاء الاصطناعي");
        final CharSequence[] items = {
            PuregramConstants.PROVIDER_GEMINI + " (Google)",
            PuregramConstants.PROVIDER_GROQ + " (Llama-3-Vision)",
            PuregramConstants.PROVIDER_OPENAI_COMPATIBLE + " (مخصص/OpenAI)"
        };
        final String[] keys = {
            PuregramConstants.PROVIDER_GEMINI,
            PuregramConstants.PROVIDER_GROQ,
            PuregramConstants.PROVIDER_OPENAI_COMPATIBLE
        };

        builder.setItems(items, (dialog, which) -> {
            PuregramConfig.getInstance().setAIProvider(keys[which]);
            dialog.dismiss();
            if (listAdapter != null) {
                listAdapter.notifyDataSetChanged();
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
            return pos == aiProviderRow || pos == cloudProviderRow || pos == saveRow || pos == syncRow;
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
                        cell.setText("منظومة الذكاء الاصطناعي (AI Provider)");
                    } else if (position == cloudHeaderRow) {
                        cell.setText("منظومة السحابة والقواعد (Cloud Storage)");
                    }
                    break;
                }
                case 2: {
                    TextSettingsCell cell = (TextSettingsCell) holder.itemView;
                    if (position == aiProviderRow) {
                        cell.setTextAndValue("مزود الذكاء الاصطناعي", PuregramConfig.getInstance().getAIProvider(), true);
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
                    if (position == aiApiKeyRow) {
                        cell.setText(currentAiKey, true);
                        cell.getTextView().setHint("مفتاح API الخاص بالذكاء الاصطناعي");
                        newWatcher = new TextWatcher() {
                            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                            @Override public void afterTextChanged(Editable s) { currentAiKey = s.toString(); }
                        };
                    } else if (position == aiBaseUrlRow) {
                        cell.setText(currentAiBaseUrl, true);
                        cell.getTextView().setHint("رابط API مخصص (اختياري لـ Groq/OpenAI)");
                        newWatcher = new TextWatcher() {
                            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                            @Override public void afterTextChanged(Editable s) { currentAiBaseUrl = s.toString(); }
                        };
                    } else if (position == aiModelRow) {
                        cell.setText(currentAiModel, false);
                        cell.getTextView().setHint("اسم النموذج (مثال: gemini-2.5-flash-lite / llama-3.2-11b)");
                        newWatcher = new TextWatcher() {
                            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                            @Override public void afterTextChanged(Editable s) { currentAiModel = s.toString(); }
                        };
                    } else if (position == cloudUrlRow) {
                        cell.setText(currentCloudUrl, true);
                        cell.getTextView().setHint("رابط السحابة (Supabase / Firebase URL)");
                        newWatcher = new TextWatcher() {
                            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                            @Override public void afterTextChanged(Editable s) { currentCloudUrl = s.toString(); }
                        };
                    } else if (position == cloudKeyRow) {
                        cell.setText(currentCloudKey, false);
                        cell.getTextView().setHint("مفتاح السحابة (Anon Key / Auth Secret)");
                        newWatcher = new TextWatcher() {
                            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                            @Override public void afterTextChanged(Editable s) { currentCloudKey = s.toString(); }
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
                        cell.setText("تتيح لك هذه الشاشة التبديل بمرونة بين أي مزود ذكاء اصطناعي (مثل Google Gemini أو Groq أو خوادم محلية) وأي خدمة سحابية لحفظ القنوات المفحوصة. تتم المزامنة بتشفير آمن.");
                    }
                    break;
                }
            }
        }

        @Override
        public int getItemViewType(int position) {
            if (position == aiHeaderRow || position == cloudHeaderRow) {
                return 1;
            } else if (position == aiProviderRow || position == cloudProviderRow || position == saveRow || position == syncRow) {
                return 2;
            } else if (position == aiApiKeyRow || position == aiBaseUrlRow || position == aiModelRow || position == cloudUrlRow || position == cloudKeyRow) {
                return 3;
            } else if (position == aiShadowRow || position == cloudShadowRow) {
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
