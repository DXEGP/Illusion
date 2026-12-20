[numthreads(64, 1, 1)]
void ValidatePageVisibility(uint3 thread : SV_DispatchThreadID) {
    if (thread.x == 0u) {
        uint meshlets = asuint(terrainVrsBand.x);
        uint x = asuint(terrainVrsBand.y);
        bool testRegion = asuint(terrainVrsBand.z) != 0u;
        bool firstRegionOccluded = asuint(terrainVrsBand.w) != 0u;
        for (uint i = 0u; i < terrainSectionCount; ++i) {
            uint base = 32u + 32u * i;
            uint4 stream = terrainVisible.Load4(base);
            uint4 origin = terrainVisible.Load4(base + 16u);
            uint sectionX = x + (testRegion ? 16u * (i & 1u) : 0u);
            uint4 expectedStream = uint4(terrainReserved + i, 200u + i, 3u + meshlets * i, meshlets);
            uint4 expectedOrigin = uint4(sectionX, 0u, asuint(terrainVrsBand.z) == 2u ? 0u : 28u, 300u + i);
            if (firstRegionOccluded && i < 64u) {
                expectedStream = 0u;
                expectedOrigin = 0u;
            }
            if (any(stream != expectedStream) || any(origin != expectedOrigin)) {
                uint ignored;
                terrainVisible.InterlockedOr(4u, 8u, ignored);
            }
        }
    }
    FinalizeTerrainArguments(thread);
}
