package com.dts.dts_learning_intelligence.service;

import java.util.Set;

public final class SimulationV2 {
    public static final String BANK = "dts-simulation-120-mp4-v2";
    private static final Set<String> LICENSES = Set.of(
            "B", "C1", "C", "D1", "D2", "D", "BE", "C1E", "CE", "D1E", "D2E", "DE");
    private SimulationV2() {}
    public static boolean supported(String code) { return code != null && LICENSES.contains(code); }
}
