package org.telegram.messenger;

import org.telegram.messenger.regular.BuildConfig;

public class ApplicationLoaderImpl extends ApplicationLoader {
    @Override
    protected String onGetApplicationId() {
        if (applicationContext != null) {
            return applicationContext.getPackageName();
        }
        return BuildConfig.APPLICATION_ID;
    }
}
