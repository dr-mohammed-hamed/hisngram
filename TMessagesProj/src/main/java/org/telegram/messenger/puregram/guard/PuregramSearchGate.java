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

    public static boolean isLocalAllowedRequest(TLObject object) {
        return object instanceof TLRPC.TL_messages_search
                || object instanceof TLRPC.TL_channels_getParticipants;
    }

    public static boolean shouldBlock(TLObject object) {
        if (PuregramBridge.areMiniAppsDisabled() && object instanceof TL_bots.getPopularAppBots) {
            return true;
        }
        return PuregramBridge.isGlobalSearchDisabled() && isGlobalSearchRequest(object) && !isLocalAllowedRequest(object);
    }

    public static TLRPC.TL_error blockedError() {
        TLRPC.TL_error err = new TLRPC.TL_error();
        err.code = 400;
        err.text = "GLOBAL_SEARCH_DISABLED";
        return err;
    }
}
