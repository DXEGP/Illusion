[numthreads(1, 1, 1)]
void InitializeResidentProbe(uint3 thread : SV_DispatchThreadID) {
    InitializeTerrain(thread);
    for (uint section = 0u; section < terrainSectionCount; ++section) {
        terrainVisible.Store4(32u + 32u * section, 0u);
        terrainVisible.Store4(48u + 32u * section, 0u);
    }
}
