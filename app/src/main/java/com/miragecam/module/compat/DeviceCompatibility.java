package com.miragecam.module.compat;

import com.miragecam.module.shared.DeviceProfile;
import com.miragecam.module.shared.DeviceTier;
import java.util.Locale;
import kotlin.Pair;

/**
 * Adaptive SoC- and OEM-aware hardware profiles across Android 12-17 devices.
 * Limits are conservative runtime defaults tuned for stability and thermal efficiency.
 */
public final class DeviceCompatibility {
    private DeviceCompatibility() {}

    private static final long MB = 1024L * 1024L;

    private static String norm(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean containsAny(String value, String... tokens) {
        if (value.isEmpty()) return false;
        for (String t : tokens) {
            if (value.contains(t)) return true;
        }
        return false;
    }

    private static boolean startsWithAny(String value, String... prefixes) {
        if (value.isEmpty()) return false;
        for (String p : prefixes) {
            if (value.startsWith(p)) return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static Pair<Integer, Integer>[] sizes(boolean vgaFirst) {
        return vgaFirst
            ? new Pair[] {new Pair<>(640, 480), new Pair<>(320, 240), new Pair<>(352, 288), new Pair<>(480, 360)}
            : new Pair[] {new Pair<>(320, 240), new Pair<>(352, 288), new Pair<>(480, 360), new Pair<>(640, 480)};
    }

    private static boolean hasAggressiveOemBgLimits(String maker, String product, String model) {
        return containsAny(maker,
                "xiaomi", "redmi", "poco", "oppo", "realme", "oneplus",
                "vivo", "iqoo", "huawei", "honor", "tecno", "infinix",
                "itel", "meizu", "nubia", "zte")
            || containsAny(product, "miui", "hyperos", "coloros", "funtouch", "originos")
            || containsAny(model, "poco", "redmi", "realme", "oppo", "vivo", "iqoo", "honor");
    }

    private static String buildDisplayName(String model, String device, String manufacturer) {
        String m = model == null ? "" : model.trim();
        String d = device == null ? "" : device.trim();
        String maker = manufacturer == null ? "" : manufacturer.trim();
        if (!m.isEmpty()) {
            if (!maker.isEmpty() && !m.toLowerCase(Locale.ROOT).startsWith(maker.toLowerCase(Locale.ROOT))) {
                // Keep clean names like "Pixel 8 Pro" or "POCO X5 5G" without duplicating brand
                String ml = m.toLowerCase(Locale.ROOT);
                if (ml.startsWith("pixel") || ml.startsWith("poco") || ml.startsWith("redmi")
                        || ml.startsWith("realme") || ml.startsWith("oneplus") || ml.startsWith("galaxy")) {
                    return m;
                }
                return maker + " " + m;
            }
            return m;
        }
        return !d.isEmpty() ? d : "Android";
    }

    public static DeviceProfile detect(
            String device,
            String model,
            String product,
            String hardware,
            String board,
            String socModel,
            String manufacturer
    ) {
        String d = norm(device);
        String m = norm(model);
        String p = norm(product);
        String hw = norm(hardware);
        String b = norm(board);
        String soc = norm(socModel);
        String maker = norm(manufacturer);

        boolean mtk = startsWithAny(hw, "mt") || startsWithAny(b, "mt") || startsWithAny(soc, "mt")
            || containsAny(soc, "dimensity", "helio", "mediatek");
        boolean qcom = containsAny(hw, "qcom", "qualcomm")
            || startsWithAny(soc, "sm", "sdm", "qcm", "qcs", "snapdragon")
            || containsAny(soc, "snapdragon", "qualcomm")
            || containsAny(b, "kalama", "pineapple", "sun", "taro", "lahaina", "kona", "holi", "garnet", "crow", "cliffs");
        boolean tensor = containsAny(soc, "tensor", "gs101", "gs201", "zuma", "laguna")
            || containsAny(hw, "slider", "cloudripper", "shiba", "husky", "tokay", "caiman", "komodo")
            || (maker.equals("google") && m.startsWith("pixel") && !qcom);
        boolean exynos = containsAny(soc, "exynos", "s5e") || containsAny(hw, "exynos", "samsungexynos", "s5e")
            || startsWithAny(b, "s5e", "erd", "universal");
        boolean kirin = containsAny(soc, "kirin", "hi36", "hi62") || startsWithAny(hw, "kirin", "hi36", "hi62");
        boolean unisoc = containsAny(soc, "unisoc", "sprd", "ums", "sc9", "t606", "t610", "t612", "t616", "t618", "t700", "t760", "t820")
            || startsWithAny(hw, "ums", "sp9", "sc9", "s9863");

        boolean bgLimits = hasAggressiveOemBgLimits(maker, p, m);
        String displayName = buildDisplayName(model, device, manufacturer);
        String rawSoc = socModel == null ? "" : socModel.trim();
        String chipLabel = !rawSoc.isEmpty() ? rawSoc
            : tensor ? "Google Tensor"
            : qcom ? "Qualcomm Snapdragon"
            : mtk ? "MediaTek"
            : exynos ? "Samsung Exynos"
            : kirin ? "HiSilicon Kirin"
            : unisoc ? "Unisoc"
            : !hw.isEmpty() ? hardware.trim()
            : "Generic";

        // 1. Flagship SoCs: Snapdragon 8-series, Dimensity 8000/9000-series, Tensor, Exynos 2xxx
        boolean isQcomFlagship = startsWithAny(soc, "sm82", "sm83", "sm84", "sm85", "sm86", "sm87", "sm88")
            || containsAny(soc, "8 gen", "8 elite", "8s gen", "888", "870", "865")
            || containsAny(b, "sun", "pineapple", "kalama", "taro", "lahaina", "kona", "cliffs");
        boolean isMtkFlagship = startsWithAny(soc, "mt698", "mt699", "mt6893", "mt6895", "mt6896", "mt6897")
            || containsAny(soc, "dimensity 9", "dimensity 8");
        boolean isExynosFlagship = containsAny(soc, "2100", "2200", "2400", "2500", "s5e9925", "s5e9935", "s5e9945", "s5e9955");

        if (isQcomFlagship || isMtkFlagship || tensor || isExynosFlagship) {
            return new DeviceProfile(
                DeviceTier.FLAGSHIP,
                displayName,
                chipLabel,
                30,
                2560,
                1440,
                48L * MB,
                4,
                4,
                new int[] {4194304, 2097152, 1048576},
                sizes(true),
                true,
                mtk,
                qcom,
                bgLimits
            );
        }

        // 2. Mid-range SoCs: Snapdragon 7xx / 695 / 6 Gen, Dimensity 700-7300, Exynos 1380/1480/1580, Kirin
        boolean isQcomMid = startsWithAny(soc, "sm7", "sm6375", "sm6450", "sm6475")
            || containsAny(soc, "7 gen", "7s gen", "7+ gen", "778", "782", "695", "6 gen")
            || containsAny(b, "holi", "garnet", "crow", "marble", "cupid")
            || d.startsWith("moonstone") || p.startsWith("moonstone");
        boolean isMtkMid = startsWithAny(soc, "mt683", "mt685", "mt687", "mt688", "mt6891")
            || containsAny(soc, "dimensity 7", "dimensity 6", "dimensity 1", "dimensity 900", "dimensity 920", "dimensity 800");
        boolean isExynosMid = containsAny(soc, "1380", "1480", "1580", "s5e8835", "s5e8845", "s5e8855");

        if (isQcomMid || isMtkMid || isExynosMid || kirin) {
            return new DeviceProfile(
                DeviceTier.MID_RANGE,
                displayName,
                chipLabel,
                24,
                2560,
                1280,
                32L * MB,
                4,
                3,
                new int[] {2097152, 4194304, 1048576},
                sizes(true),
                true,
                mtk,
                qcom,
                bgLimits
            );
        }

        // 3. Budget / Entry SoCs: MediaTek Helio G/P/A (MT67xx), Snapdragon 4xx/662/680/685, Exynos 850/1280, Unisoc
        boolean isMtkBudget = startsWithAny(hw, "mt67", "mt65") || startsWithAny(b, "mt67")
            || startsWithAny(soc, "mt67") || containsAny(soc, "helio")
            || d.startsWith("rosemary") || p.startsWith("rosemary");
        boolean isQcomBudget = startsWithAny(soc, "sm4", "sm61", "sm62", "sdm4", "sdm6")
            || containsAny(soc, "680", "685", "662", "4 gen");
        boolean isExynosBudget = containsAny(soc, "850", "1280", "1330", "s5e8825", "s5e3830");

        if (isMtkBudget || isQcomBudget || isExynosBudget || unisoc) {
            return new DeviceProfile(
                DeviceTier.BUDGET,
                displayName,
                chipLabel,
                20,
                2048,
                1080,
                20L * MB,
                3,
                3,
                new int[] {2097152, 1048576, 524288, 4194304},
                sizes(false),
                true,
                mtk,
                qcom,
                bgLimits
            );
        }

        // 4. Universal safe default for all other Android 12-17 devices and emulators
        return new DeviceProfile(
            DeviceTier.GENERIC,
            displayName,
            chipLabel,
            24,
            2048,
            1280,
            24L * MB,
            3,
            3,
            new int[] {2097152, 4194304, 1048576},
            sizes(false),
            true,
            mtk,
            qcom,
            bgLimits
        );
    }
}
