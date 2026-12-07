package gregtech.api.pollution.effect;

import gregtech.api.pollution.PollutionTypes;

public final class EffectProfiles {

    public static final EffectProfile MAINTENANCE = EffectProfile.builder()
        .stat(
            PollutionTypes.AIR,
            MachineStats.MAINTENANCE,
            Response.builder()
                .startingPoint(100_000, 1)
                .linearTo(1_000_000, 3)
                .linearTo(5_000_000, 10)
                .build())
        .build();

    private EffectProfiles() {}
}
