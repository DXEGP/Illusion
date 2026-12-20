cbuffer DXRMVelocity : register(b0, space0) {
    float4x4 PrevViewProj;
    float4x4 InvCurrViewProj;
    float2 ScreenSize;
        // x = 物体行数（0 表示没有物体），y = 位移像素上限。
    float2 ObjectParams;
    // 本帧抖动带来的像素偏移。uv 是抖动后的屏幕位置，PrevViewProj 是未抖动的
    // 上一帧投影，所以位移里混着这份 jitter，必须减掉才是去抖动空间的位移。
    float2 JitterPixels;
    // 上一帧的抖动保留在共享参数块，供 resolve 侧按自身历史约定使用；本 pass 的运动输出不加入它。
    float2 PrevJitterPixels;
    // 两帧之间相机平移的增量（本帧 − 上一帧）。深度反投影出的是**相对本帧相机**的
    // 位置，而 PrevViewProj 的视图矩阵只有旋转，所以必须补上这段平移，否则相机自己
    // 走动/侧移造成的视差整块丢失。
    float3 CameraDelta;
    float RasterGuideMode;
};

Texture2D<float> DXRMDepth : register(t1, space0);
SamplerState DXRMDepthSampler : register(s1, space0);

// texel buffer：每个 float 一个元素（绑定类型 2 + texelFormat = R32_FLOAT）。
Buffer<float> DXRMObjects : register(t2, space0);
Texture2D<float4> DXRMRasterGuide : register(t3, space0);

static const uint OBJECT_ROW_FLOATS = 16;
static const uint OBJECT_FIELD_CUR_X = 1;
static const uint OBJECT_FIELD_PREV_X = 5;
static const uint OBJECT_FIELD_HALF_X = 8;
static const uint OBJECT_FIELD_YAW = 11;

// 盒子上再外扩一点：挥臂/摆腿的顶点会短暂越出 AABB，不外扩就会漏掉肢体
// （漏掉只是退回相机重投影，不会更差，但能补上就补）。
static const float OBJECT_BOX_MARGIN = 0.25;

float loadObjectField(uint index) {
    return DXRMObjects.Load(index).x;
}

// 画世界 AABB 的八个角：轴对齐盒 + 绕 Y 轴 yaw，正好八个顶点，用下标位选正负号。
float3 objectCorner(float3 center, float3 halfExtent, float yaw, uint index) {
    float3 corner = float3((index & 1u) == 0u ? -halfExtent.x : halfExtent.x,
                           (index & 2u) == 0u ? -halfExtent.y : halfExtent.y,
                           (index & 4u) == 0u ? -halfExtent.z : halfExtent.z);
    float c = cos(yaw);
    float s = sin(yaw);
    return center + float3(corner.x * c - corner.z * s, corner.y, corner.x * s + corner.z * c);
}

// 像素的世界位置是否落在该物体**上一帧**的盒子里。用上一帧的盒子（而不是本帧的）是
// 有意的：本 pass 读到的深度、反投影出的世界位置描述的都是**本帧**的几何，所以匹配时
// 问的是"本帧这个位置，上一帧属于哪个物体"。
bool insideObjectBox(float3 world, uint base) {
    float3 center = float3(loadObjectField(base + OBJECT_FIELD_CUR_X),
                           loadObjectField(base + OBJECT_FIELD_CUR_X + 1u),
                           loadObjectField(base + OBJECT_FIELD_CUR_X + 2u));
    float3 halfExtent = float3(loadObjectField(base + OBJECT_FIELD_HALF_X),
                               loadObjectField(base + OBJECT_FIELD_HALF_X + 1u),
                               loadObjectField(base + OBJECT_FIELD_HALF_X + 2u))
                        + OBJECT_BOX_MARGIN;
    float yaw = loadObjectField(base + OBJECT_FIELD_YAW);

    float3 minCorner = float3(1e30, 1e30, 1e30);
    float3 maxCorner = float3(-1e30, -1e30, -1e30);
    for (uint i = 0u; i < 8u; ++i) {
        float3 corner = objectCorner(center, halfExtent, yaw, i);
        minCorner = min(minCorner, corner);
        maxCorner = max(maxCorner, corner);
    }
    return all(world >= minCorner) && all(world <= maxCorner);
}

struct VelocityGuides {
    float2 motion : SV_Target0;
    float coverage : SV_Target1;
};

VelocityGuides motionGuides(float2 motion, uint coverage) {
    VelocityGuides output;
    if (!all(isfinite(motion)) || any(abs(motion) > 65504.0)) {
        motion = 0.0;
        coverage = 1u;
    }
    output.motion = motion;
    output.coverage = float(coverage) / 255.0;
    return output;
}

VelocityGuides main(float4 position : SV_Position) {
    float2 uv = position.xy / ScreenSize;
    float depth = DXRMDepth.SampleLevel(DXRMDepthSampler, uv, 0).r;
    if (!isfinite(depth) || depth < 0.0 || depth > 1.0) return motionGuides(0.0, 1u);
    uint coverage = 3u;
    if (RasterGuideMode > 0.5) {
        float4 guide = DXRMRasterGuide.Load(int3(uint2(position.xy), 0));
        if (!all(isfinite(guide))) coverage = 1u;
        else if (guide.w > 0.5) {
            coverage = 1u;
            if ((guide.z >= 0.0 && guide.z == depth) ||
                (guide.z == @CELESTIAL_VALID@ && depth == 0.0)) {
                return motionGuides(guide.xy, 3u);
            }
            bool oit = RasterGuideMode == @VALIDATE_OIT@ && guide.z == @OIT_SURFACE@;
            if ((guide.z == @CAMERA_SURFACE@ || oit) && guide.x >= depth && guide.x <= 1.0) {
                depth = guide.x;
                coverage = 3u;
            }
        }
    }
    float4 ndc = float4(uv.x * 2.0 - 1.0, 1.0 - uv.y * 2.0, depth, 1.0);
    float4 world = mul(InvCurrViewProj, ndc);
    if (!all(isfinite(world))) return motionGuides(0.0, 1u);
    float4 prevClip;
    if (depth == 0.0) {
        prevClip = mul(PrevViewProj, float4(world.xyz, 0.0));
    } else {
        if (abs(world.w) < 1e-6) return motionGuides(0.0, 1u);
        world /= world.w;
        prevClip = mul(PrevViewProj, float4(world.xyz + CameraDelta, 1.0));
    }
    // 点在上一帧相机背后（w<0）时绝不能再做 xy/w：负的 w 会把屏幕位置镜像到另一边，
    // 得到一个量级看着合理、实际指向别处的位移，DLSS 照着它去历史缓冲取错颜色（沙地
    // 变白、树叶变紫，只在转视角/走动时闪一下）。这种像素没有对应点，报 0 交给 disocclusion。
    // `abs(prevClip.w) < 1e-6` 只挡住数值退化，恰好放过了 w<0 这一整类。
    if (!all(isfinite(prevClip)) || prevClip.w <= 1e-4) {
        return motionGuides(0.0, 1u);
    }
    float2 prevNdc = prevClip.xy / prevClip.w;
    float2 prevUv = float2(prevNdc.x * 0.5 + 0.5, 0.5 - prevNdc.y * 0.5);
    // 运动向量方向是「从本帧指向该像素在上一帧的位置」，即 prevPos - curPos；写成
    // `uv - prevUv` 方向整体反了，静止时两边都是 0 看不出来，一动就在运动方向上拖出
    // 永不收敛的残影（机制见 docs/antialiasing/README.md 的速度缓冲一节）。
    float2 motion = (prevUv - uv) * ScreenSize + float2(JitterPixels.x, -JitterPixels.y);
    // NaN/inf 兜底：NaN 参与的比较恒为假，所以用"取反的 <=" 写法把它一并挡掉。上一条
    // 守卫之后这里理论上不会触发，留着是因为一旦传出去就是一整块画面的错色。
    if (!(dot(motion, motion) <= 1.0e12)) {
        return motionGuides(0.0, 1u);
    }
    if (depth == 0.0) return motionGuides(motion, coverage);
    // 先到先得 —— 行是按「上一帧采集顺序」排的，一个像素落在多个盒子里时
    // （嵌套的乘客/坐骑、相邻的掉落物）取第一行，够用且稳定。
    uint rowLimit = (uint)ObjectParams.x;
    for (uint row = 0u; row < rowLimit; ++row) {
        uint base = row * OBJECT_ROW_FLOATS;
        if (!insideObjectBox(world.xyz, base)) {
            continue;
        }
        // 这个像素现在看到的是物体的表面点。它上一帧在哪儿？物体是刚体平移，
        // 所以上一帧位置 = 本帧世界位置 + (上一帧物体位置 - 本帧物体位置)。
        // 这是**精确**的对应关系，不需要也不应该去借物体中心的屏幕位移来近似。
        float3 cur = float3(loadObjectField(base + OBJECT_FIELD_CUR_X),
                            loadObjectField(base + OBJECT_FIELD_CUR_X + 1u),
                            loadObjectField(base + OBJECT_FIELD_CUR_X + 2u));
        float3 prv = float3(loadObjectField(base + OBJECT_FIELD_PREV_X),
                            loadObjectField(base + OBJECT_FIELD_PREV_X + 1u),
                            loadObjectField(base + OBJECT_FIELD_PREV_X + 2u));
        float3 prevWorld = world.xyz + (prv - cur) + CameraDelta;
        float4 prevObjectClip = mul(PrevViewProj, float4(prevWorld, 1.0));
        // 同 main 里的守卫：w<=0 会把位置镜像到画面另一处，得到假位移（见上）。
        if (prevObjectClip.w <= 1e-4) {
            continue;
        }
        float2 prevObjectNdc = prevObjectClip.xy / prevObjectClip.w;
        float2 prevObjectUv = float2(prevObjectNdc.x * 0.5 + 0.5, 0.5 - prevObjectNdc.y * 0.5);
        // 同上：未抖动网格之间的位移；jitter 在像素坐标里的实际位移是
        // `(+J.x, -J.y)`（y 反号，理由见上面 motion 的注释）。
        float2 objectMotion = (prevObjectUv - uv) * ScreenSize + float2(JitterPixels.x, -JitterPixels.y);
        // 坏匹配（张冠李戴的行）位移会大得离谱，直接丢掉，回退相机重投影。
        if (dot(objectMotion, objectMotion) > ObjectParams.y * ObjectParams.y) {
            continue;
        }
        return motionGuides(objectMotion, coverage);
    }
    return motionGuides(motion, coverage);
}

