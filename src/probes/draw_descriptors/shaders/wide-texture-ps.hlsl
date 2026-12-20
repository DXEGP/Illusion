Texture2D<float4> Input : register(t35);
cbuffer LastColor : register(b37) { uint lastGreen; };
float4 main() : SV_Target0 {
    return float4(Input.Load(int3(0, 0, 0)).r, float(lastGreen) / 255.0f, 0.0f, 1.0f);
}
