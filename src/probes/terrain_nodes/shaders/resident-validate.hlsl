[numthreads(64, 1, 1)]
void ValidateResidentProbe(uint3 thread : SV_DispatchThreadID) {
    if (thread.x == 0u) {
        for (uint section = 0u; section < terrainSectionCount; ++section) {
            uint4 stream = 0u, origin = 0u;
            bool written = terrainReserved == 0u ?
                (section == 3u || section == 8u || section == 34u || section == 35u || section == 66u ||
                 (terrainVrsBand.x == 0.0 && (section == 67u || section == 68u)) || section == 69u) :
                terrainReserved == 1u && (section == 1u || section == 14u || section == 40u);
            if (written) {
                stream = uint4(100u + section, 200u + section, 3u + section, 1u);
                uint x = section == 69u ? asuint(-32) : section >= 3u && section <= 66u ? 16u : 0u;
                origin = uint4(x, 0u, section < 67u ? 28u : 0u,
                    asuint(0.125 + float(section) / 128.0 + float(terrainReserved) * 0.125));
            }
            uint at = 32u + 32u * section;
            if (any(terrainVisible.Load4(at) != stream) || any(terrainVisible.Load4(at + 16u) != origin)) {
                uint ignored;
                terrainVisible.InterlockedOr(4u, 8u, ignored);
            }
        }
    }
    FinalizeTerrainArguments(thread);
}
