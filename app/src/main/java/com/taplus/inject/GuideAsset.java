package com.taplus.inject;

import android.view.View;

/** Resolve the portal guide bound to the selected Lottie view in either capture path. */
public final class GuideAsset {
    private GuideAsset() {}

    // Snapshot the selected guide's actual asset on the UI thread, before the list can rebind it.
    public static String find(View view) {
        if (!"com.miui.contentextension".equals(view.getContext().getPackageName()) || view.getId() == View.NO_ID
                || !"com.airbnb.lottie.LottieAnimationView".equals(view.getClass().getName())) return null;
        try {
            String prefix;
            switch (view.getResources().getResourceEntryName(view.getId())) {
                case "copy_animation": prefix = "copy_"; break;
                case "taplus_one_finger_gif": prefix = "one_finger_"; break;
                case "taplus_double_finger_gif": prefix = "double_finger_"; break;
                default: return null;
            }
            // GuidePreference calls fromAsset(...).setComposition(...), leaving animationName unset.
            Object composition = view.getClass().getMethod("getComposition").invoke(view);
            if (composition == null) return null;
            Class<?> cache = view.getClass().getClassLoader().loadClass("com.airbnb.lottie.model.LottieCompositionCache");
            Object instance = cache.getMethod("getInstance").invoke(null);
            java.lang.reflect.Method get = cache.getMethod("get", String.class);
            for (String variant : new String[]{"phone_light", "phone_dark", "lhasa_light", "lhasa_dark"}) {
                String asset = prefix + variant + ".json";
                if (get.invoke(instance, "asset_" + asset) == composition) return asset;
            }
        } catch (Exception | LinkageError ignored) {
            // Unknown host/player version, keep the regular layout capture path.
        }
        return null;
    }
}
