// SPDX-License-Identifier: Apache-2.0

package android.app;

import android.content.res.Configuration;
import android.os.LocaleList;

import java.util.Locale;

/** Locale aliases used by the stock Athens TSM client. */
final class AthensStockTsmLocale {
    private AthensStockTsmLocale() {}

    static Configuration adjustStockTsmLocale(String resourcePath, Configuration config) {
        if (!"/system_ext/app/AthensStockMITSMClient/MITSMClient.apk".equals(resourcePath)) {
            return config;
        }
        final LocaleList locales = config.getLocales();
        if (locales.isEmpty()) return config;

        // The stock TSM client compares the primary resource locale with these exact constants.
        final Locale locale = locales.get(0);
        final Locale legacyLocale = switch (locale.toLanguageTag()) {
            case "zh-Hans-CN" -> Locale.SIMPLIFIED_CHINESE;
            case "zh-Hant-TW" -> Locale.TRADITIONAL_CHINESE;
            default -> null;
        };
        if (legacyLocale == null) return config;

        final Configuration adjusted = new Configuration(config);
        adjusted.setLocales(new LocaleList(legacyLocale, locales));
        return adjusted;
    }
}
