package org.telegram.messenger.puregram.model;

import org.telegram.messenger.puregram.config.PuregramConstants;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class ChannelScanResult {
    public boolean shouldBan;
    public String reason = "";
    public int confidence = 0;
    public String details = "";
    public List<String> detectedContent = new ArrayList<>();
    public String provider = "";
    public boolean hasError = false;
    public String errorMessage = "";

    /**
     * يُفعل عندما تكون النتيجة قد خُزنت سلفاً ومباشرة داخل Cloudflare D1
     * بواسطة خادم فحص الذكاء الاصطناعي (/inspect).
     */
    public boolean savedInCloudByGateway = false;

    /**
     * Explicit verdict status returned by Cloudflare Worker D1 ("blocked" | "review" | "allowed").
     * When non-empty and recognized, client classification honors this first to stay in lockstep
     * with the server verdict.
     */
    public String serverVerdictStatus = "";

    public ChannelScanResult() {}

    public static ChannelScanResult error(String error) {
        ChannelScanResult res = new ChannelScanResult();
        res.hasError = true;
        res.errorMessage = error != null ? error : "Unknown error";
        res.shouldBan = false;
        res.confidence = 0;
        return res;
    }

    private String normalizedServerVerdict() {
        if (serverVerdictStatus == null) {
            return "";
        }
        String s = serverVerdictStatus.trim().toLowerCase(Locale.ROOT);
        if ("blocked".equals(s) || "review".equals(s) || "allowed".equals(s)) {
            return s;
        }
        return "";
    }

    public boolean isBanned() {
        if (hasError) {
            return false;
        }
        String server = normalizedServerVerdict();
        if (!server.isEmpty()) {
            return "blocked".equals(server);
        }
        return shouldBan && confidence >= 80;
    }

    public boolean isReview() {
        if (hasError) {
            return false;
        }
        String server = normalizedServerVerdict();
        if (!server.isEmpty()) {
            return "review".equals(server);
        }
        return shouldBan && confidence < 80;
    }

    /**
     * Clean-side gray zone: a "clean" verdict is publishable as verified-clean only
     * when the model committed to it (confidence &gt;= MIN_CLEAN_CONFIDENCE) with a
     * non-empty reason. Anything weaker is fail-closed REVIEW — this closes the
     * 10-24 incident class where failed/unsure scans were cloud-published clean.
     */
    public boolean isUnverified() {
        if (hasError) {
            return false;
        }
        String server = normalizedServerVerdict();
        if (!server.isEmpty() && (!"allowed".equals(server) || "ADMIN_LOCK".equals(provider))) {
            return false;
        }
        return !shouldBan
                && (confidence < PuregramConstants.MIN_CLEAN_CONFIDENCE
                    || reason == null || reason.trim().isEmpty());
    }

    /** True whenever the cache/cloud classification must be fail-closed REVIEW. */
    public boolean isFailClosedReview() {
        return isReview() || isUnverified();
    }

    public boolean hasError() {
        return hasError;
    }
}
