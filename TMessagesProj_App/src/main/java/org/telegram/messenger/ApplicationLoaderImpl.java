package org.telegram.messenger;

import org.telegram.messenger.regular.BuildConfig;

public class ApplicationLoaderImpl extends ApplicationLoader {
    @Override
    public void onCreate() {
        super.onCreate();
        org.telegram.messenger.puregram.PuregramShield.init();
    }

    @Override
    protected String onGetApplicationId() {
        if (applicationContext != null) {
            return applicationContext.getPackageName();
        }
        return BuildConfig.APPLICATION_ID;
    }
}
