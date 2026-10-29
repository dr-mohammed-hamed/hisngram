package org.telegram.messenger.puregram.model;

import java.util.ArrayList;
import java.util.List;

public class ChannelScanData {
    public long channelId;
    public boolean isBot = false;
    public boolean forceRescan = false;
    public String channelTitle = "";
    public String channelUsername = "";
    public String channelDescription = "";
    public int membersCount = 0;
    public byte[] channelLogoBytes;
    public List<String> textMessages = new ArrayList<>();
    public List<byte[]> photoBytesList = new ArrayList<>();

    public ChannelScanData(long channelId) {
        this.channelId = channelId;
    }

    public String getFormattedSummaryText() {
        StringBuilder sb = new StringBuilder();
        sb.append("=== معلومات القناة ===\n");
        sb.append("📢 اسم القناة: ").append(channelTitle).append("\n");
        if (channelUsername != null && !channelUsername.isEmpty()) {
            sb.append("🔗 المعرف: @").append(channelUsername).append("\n");
        }
        if (membersCount > 0) {
            sb.append("👥 عدد الأعضاء: ").append(membersCount).append("\n");
        }
        if (channelDescription != null && !channelDescription.isEmpty()) {
            sb.append("📝 الوصف: ").append(channelDescription).append("\n");
        }
        sb.append("\n=== عينات الرسائل الحديثة ===\n");
        for (int i = 0; i < textMessages.size(); i++) {
            sb.append("[").append(i + 1).append("] ").append(textMessages.get(i)).append("\n");
        }
        return sb.toString();
    }
}
