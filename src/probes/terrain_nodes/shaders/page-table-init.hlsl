[numthreads(1, 1, 1)]
void InitializeCheckedTerrain(uint3 thread : SV_DispatchThreadID) {
    InitializeTerrain(thread);
    if (asuint(terrainVrsBand.w) != 0u) {
        for (uint i = 0u; i < 64u; ++i) {
            terrainVisible.Store4(32u + 32u * i, 0u);
            terrainVisible.Store4(48u + 32u * i, 0u);
        }
    }
}
