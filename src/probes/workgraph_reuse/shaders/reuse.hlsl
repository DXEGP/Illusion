struct InputRecord { uint offset; uint value; };
cbuffer InputConstants : register(b0) { uint cbvValue; uint cbvPadding[63]; };
ByteAddressBuffer input : register(t0);
RWByteAddressBuffer output0 : register(u0);
RWByteAddressBuffer output1 : register(u1);
[Shader("node")][NodeLaunch("thread")][NodeIsProgramEntry]
void Entry(ThreadNodeInputRecord<InputRecord> record) {
    uint value = cbvValue + input.Load(0) + record.Get().value;
    output0.Store(record.Get().offset, value);
    output1.Store(record.Get().offset, value);
}
