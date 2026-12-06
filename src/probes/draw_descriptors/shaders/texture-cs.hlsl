Texture2D<float4> First : register(t0);
Texture2D<float4> Second : register(t1);
Texture2D<float4> Third : register(t2);
RWTexture2D<float4> Output : register(u0);
cbuffer Params : register(b0) { uint alpha; };
[numthreads(1, 1, 1)]
void main() {
    Output[uint2(0, 0)] = float4(First.Load(0).r, Second.Load(0).r, Third.Load(0).r, alpha / 255.0f);
}
