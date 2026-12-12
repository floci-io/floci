package io.floci.aws.testing;

import java.util.Locale;

public final class LocaleTestSupport {

    private LocaleTestSupport() {
    }

    /** Runs with Turkish case rules. The caller must hold the global JUnit resource lock. */
    public static void withTurkishLocale(Runnable assertions) {
        Locale previous = Locale.getDefault();
        Locale display = Locale.getDefault(Locale.Category.DISPLAY);
        Locale format = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            assertions.run();
        } finally {
            Locale.setDefault(previous);
            Locale.setDefault(Locale.Category.DISPLAY, display);
            Locale.setDefault(Locale.Category.FORMAT, format);
        }
    }
}
