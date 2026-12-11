package demo.agp.app;

import demo.agp.lib.LibHelper;

public class MainActivity {
    public String renderBanner() {
        String prefix = BuildConfig.DEBUG ? "DEV" : "PROD";
        return prefix + ":" + LibHelper.tag(String.valueOf(R.string.app_name));
    }
}
