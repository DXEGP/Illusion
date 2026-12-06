Texture2D<float4> Input : register(t0);
cbuffer DrawColor : register(b0) { uint green; };
float4 main() : SV_Target0 {
    return float4(Input.Load(int3(0, 0, 0)).r, float(green) / 255.0f, 0.0f, 1.0f);
}
