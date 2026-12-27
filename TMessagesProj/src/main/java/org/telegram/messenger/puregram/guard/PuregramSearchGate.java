package org.telegram.messenger.puregram.guard;

import org.telegram.messenger.puregram.PuregramBridge;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_bots;

/**
 * PuregramSearchGate: central choke-point for global search blocking.
 * Permanent always-on via PuregramBridge.isGlobalSearchDisabled().
 * Local search (TL_messages_search peer-scoped, TL_channels_getParticipants)
 * is explicitly whitelisted and never blocked.
 */
public final class PuregramSearchGate {

    private PuregramSearchGate() {
    }

    public static boolean isGlobalSearchRequest(TLObject object) {
        return object instanceof TLRPC.TL_messages_searchGlobal
                || object instanceof TLRPC.TL_contacts_search
                || object instanceof TLRPC.TL_channels_searchPosts
                || object instanceof TLRPC.TL_contacts_getSponsoredPeers
                || object instanceof TL_bots.getPopularAppBots;
    }

    public static boolean isInlineBotRequest(TLObject object) {
        return object instanceof TLRPC.TL_messages_getInlineBotResults
                || object instanceof TLRPC.TL_messages_sendInlineBotResult
                || object instanceof TLRPC.TL_messages_editInlineBotMessage
                || object instanceof TLRPC.TL_messages_getPreparedInlineMessage;
    }

    public static boolean isStickerOrEmojiGlobalDiscoveryRequest(TLObject object) {
        return object instanceof TLRPC.TL_messages_searchStickers
                || object instanceof TLRPC.TL_messages_searchEmojiStickerSets
                || object instanceof TLRPC.TL_messages_searchStickerSets
                || object instanceof TLRPC.TL_messages_searchCustomEmoji
                || object instanceof TLRPC.TL_messages_getStickers
                || object instanceof TLRPC.TL_messages_getFeaturedEmojiStickers
                || object instanceof TLRPC.TL_messages_getFeaturedStickers
                || object instanceof TLRPC.TL_messages_getOldFeaturedStickers
                || object instanceof TLRPC.TL_messages_getEmojiGroups
                || object instanceof TLRPC.TL_messages_getEmojiStickerGroups
                || object instanceof TLRPC.TL_messages_getEmojiStatusGroups
                || object instanceof TLRPC.TL_messages_getEmojiProfilePhotoGroups;
    }

    public static boolean isLocalAllowedRequest(TLObject object) {
        return object instanceof TLRPC.TL_messages_search
                || object instanceof TLRPC.TL_channels_getParticipants
                || object instanceof TLRPC.TL_messages_getEmojiKeywords
                || object instanceof TLRPC.TL_messages_getEmojiKeywordsDifference
                || object instanceof TLRPC.TL_messages_getEmojiKeywordsLanguages;
    }

    public static boolean shouldBlock(TLObject object) {
        if (PuregramBridge.areMiniAppsDisabled() && object instanceof TL_bots.getPopularAppBots) {
            return true;
        }
        if (PuregramBridge.areInlineBotsDisabled() && isInlineBotRequest(object)) {
            return true;
        }
        return PuregramBridge.isGlobalSearchDisabled()
                && (isGlobalSearchRequest(object) || isStickerOrEmojiGlobalDiscoveryRequest(object))
                && !isLocalAllowedRequest(object);
    }

    public static TLRPC.TL_error blockedError(TLObject object) {
        TLRPC.TL_error err = new TLRPC.TL_error();
        err.code = 400;
        if (isInlineBotRequest(object)) {
            err.text = "INLINE_BOTS_DISABLED";
        } else if (PuregramBridge.areMiniAppsDisabled() && object instanceof TL_bots.getPopularAppBots) {
            err.text = "MINI_APPS_DISABLED";
        } else if (isStickerOrEmojiGlobalDiscoveryRequest(object)) {
            err.text = "STICKER_EMOJI_GLOBAL_SEARCH_DISABLED";
        } else {
            err.text = "GLOBAL_SEARCH_DISABLED";
        }
        return err;
    }

    public static TLRPC.TL_error blockedError() {
        return blockedError(null);
    }
}
