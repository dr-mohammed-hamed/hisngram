package org.telegram.messenger.puregram.model;

import java.util.ArrayList;
import java.util.List;

public class ChannelScanResult {
    public boolean shouldBan;
    public String reason = "";
    public int confidence = 0;
    public String details = "";
    public List<String> detectedContent = new ArrayList<>();
    public String provider = "";
    public boolean hasError = false;
    public String errorMessage = "";

    public ChannelScanResult() {}

    public static ChannelScanResult error(String error) {
        ChannelScanResult res = new ChannelScanResult();
        res.hasError = true;
        res.errorMessage = error != null ? error : "Unknown error";
        res.shouldBan = false;
        res.confidence = 0;
        return res;
    }

    public boolean isBanned() {
        return !hasError && shouldBan && confidence >= 80;
    }

    public boolean isSafe() {
        return !hasError && !shouldBan;
    }

    public boolean isReview() {
        return !hasError && shouldBan && confidence < 80;
    }

    public boolean hasError() {
        return hasError;
    }
}
