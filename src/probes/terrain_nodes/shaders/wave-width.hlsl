RWByteAddressBuffer result : register(u0);
struct Record { uint unused; };
[Shader("node")][NodeLaunch("broadcasting")][NodeIsProgramEntry]
[NodeDispatchGrid(1,1,1)][NumThreads(64,1,1)]
void Entry(DispatchNodeInputRecord<Record> input, uint thread : SV_GroupIndex) {
    result.Store(thread * 4u, WaveGetLaneCount());
}
