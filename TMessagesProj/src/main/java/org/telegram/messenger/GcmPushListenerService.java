/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.messenger;

import android.text.TextUtils;

import androidx.annotation.NonNull;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

import org.telegram.messenger.puregram.push.PuregramWebPushManager;

import java.util.Map;

public class GcmPushListenerService extends FirebaseMessagingService {

    @Override
    public void onMessageReceived(RemoteMessage message) {
        if (message == null) {
            return;
        }
        String from = message.getFrom();
        Map<String, String> data = message.getData();
        long time = message.getSentTime();

        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("FCM received data: " + data + " from: " + from);
        }

        if (data != null && (data.containsKey("wp") || data.containsKey("wp_wake"))) {
            PushListenerController.processWebPushMessage(data.get("wp"), data.get("wp_wake"), time);
        } else if (data != null) {
            PushListenerController.processRemoteMessage(PushListenerController.PUSH_TYPE_FIREBASE, data.get("p"), time);
        }
    }

    @Override
    public void onNewToken(@NonNull String token) {
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("Refreshed FCM token: " + token);
        }
        if (PuregramWebPushManager.isConfigured()) {
            Utilities.globalQueue.postRunnable(() -> {
                PuregramWebPushManager.clearCachedEndpoint();
                String webPushJson = PuregramWebPushManager.getOrRegisterWebPushTokenJson(token);
                AndroidUtilities.runOnUIThread(ApplicationLoader::postInitApplication);
                if (!TextUtils.isEmpty(webPushJson)) {
                    PushListenerController.sendRegistrationToServer(PushListenerController.PUSH_TYPE_WEBPUSH, webPushJson);
                } else {
                    Utilities.stageQueue.postRunnable(() -> {
                        SharedConfig.pushStringStatus = "__WEBPUSH_FAILED__";
                        PushListenerController.sendRegistrationToServer(PushListenerController.PUSH_TYPE_WEBPUSH, null);
                    });
                }
            });
        } else {
            AndroidUtilities.runOnUIThread(() -> {
                ApplicationLoader.postInitApplication();
                PushListenerController.sendRegistrationToServer(PushListenerController.PUSH_TYPE_FIREBASE, token);
            });
        }
    }
}
