package top.weixiansen574.hybridfilexfer.core;

import org.junit.Test;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.SimpleTimeZone;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class UtilsFormattingTest {
    private static final long[] DATES = {Long.MIN_VALUE, -12219292800001L, -12219292800000L,
            -2208988800000L, -1L, 0L, 1710053999999L, 1710054000000L,
            1730613599999L, 1730613600000L, Long.MAX_VALUE};

    @Test
    public void preservesLegacyCalendarDigitsCutoverAndDateExtremes() {
        Locale originalLocale = Locale.getDefault();
        TimeZone originalZone = TimeZone.getDefault();
        try {
            for (String tag : new String[]{"en-US", "zh-CN", "ar-EG", "fa-IR", "th-TH",
                    "th-TH-u-ca-buddhist", "ja-JP-u-ca-japanese", "en-US-u-nu-arab"}) {
                Locale.setDefault(Locale.forLanguageTag(tag));
                for (String zone : new String[]{"UTC", "Asia/Shanghai", "America/New_York",
                        "Pacific/Apia", "Europe/Paris"}) {
                    TimeZone.setDefault(TimeZone.getTimeZone(zone));
                    for (long date : DATES) assertLegacy(date);
                }
            }
        } finally {
            Locale.setDefault(originalLocale);
            TimeZone.setDefault(originalZone);
        }
    }

    @Test
    public void observesTimezoneChangesEvenWhenTheIdStaysTheSame() {
        TimeZone original = TimeZone.getDefault();
        try {
            for (int offset : new int[]{0, 3600000, -18000000, 0}) {
                TimeZone.setDefault(new SimpleTimeZone(offset, "same-id"));
                assertLegacy(0L);
            }
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    public void observesLocaleChangesOnAnAlreadyUsedThread() {
        Locale original = Locale.getDefault();
        try {
            for (String tag : new String[]{"en-US", "th-TH", "ar-EG", "en-US"}) {
                Locale.setDefault(Locale.forLanguageTag(tag));
                assertLegacy(0L);
            }
        } finally {
            Locale.setDefault(original);
        }
    }

    @Test
    public void formatCategoryChangeRetainsTheExplicitDefaultLocaleContract() {
        Locale original = Locale.getDefault(Locale.Category.FORMAT);
        try {
            assertLegacy(0L);
            Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("th-TH"));
            assertLegacy(0L);
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, original);
        }
    }

    @Test
    public void eachWorkerHasAnIndependentMutableFormatter() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(8);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int worker = 0; worker < 8; worker++) {
                final int seed = worker;
                futures.add(workers.submit(() -> {
                    for (int i = 0; i < 250; i++) assertLegacy(DATES[(i + seed) % DATES.length]);
                }));
            }
            for (Future<?> future : futures) future.get(3, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(3500, TimeUnit.MILLISECONDS));
        }
    }

    private static void assertLegacy(long date) {
        String legacy = new SimpleDateFormat("yy-MM-dd HH:mm", Locale.getDefault()).format(new Date(date));
        assertEquals(legacy, Utils.formatDateTime(date));
    }
}
