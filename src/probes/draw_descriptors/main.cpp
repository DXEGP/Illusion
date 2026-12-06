#include "mcdr_abi.h"
#include "../shader_source.h"

#include <array>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
constexpr int32_t rgba8 = 4;
constexpr int32_t mapWrite = 2;
constexpr int32_t textureCopySource = 2;
constexpr int32_t textureCopyDestination = 1;
constexpr int32_t textureBinding = 4;
constexpr int32_t renderAttachment = 8;
constexpr int32_t storageBinding = 32;
constexpr int32_t bufferReadback = 1 | 8;
constexpr int32_t bufferUpload = mapWrite | 4;
constexpr int32_t width = 64;
constexpr int32_t rowBytes = width * 4;
constexpr int32_t cbvStride = 256;
constexpr int32_t uploadStride = 512;
constexpr size_t frameCount = 6;
constexpr size_t growthViews = 272;


void require(bool ok, const std::string& operation) {
    if (ok) return;
    std::array<char, 2048> error{};
    mcdrLastError(error.data(), static_cast<int32_t>(error.size()));
    throw std::runtime_error(operation + ": " + error.data());
}

struct Gpu {
    mcdr_command_ctx* context = nullptr;
    mcdr_pipeline* graphics = nullptr;
    std::vector<mcdr_object*> resources;

    mcdr_object* retain(mcdr_object* resource) {
        require(resource != nullptr, "Create resource");
        resources.push_back(resource);
        return resource;
    }

    void begin() const {
        mcdr_dx12BeginCommandList(context);
        require(mcdr_dx12IsListOpen(context) == 1, "Begin recording");
    }

    uint64_t submit() const {
        const auto fence = mcdr_dx12Submit(context);
        require(fence != 0, "Submit recording");
        return fence;
    }

    void wait(uint64_t fence) const {
        require(mcdr_dx12WaitForFence(context, fence, 60'000'000'000LL) == 1, "Wait for recording fence");
    }
};

template<size_t N>
void writeWords(mcdr_object* buffer, const std::array<uint32_t, N>& words) {
    constexpr auto bytes = static_cast<int64_t>(N * sizeof(uint32_t));
    int64_t mappedBytes = 0;
    auto* mapped = mcdr_dx12MapBuffer(buffer, 0, bytes, 0, 1, &mappedBytes);
    require(mapped != nullptr && mappedBytes >= bytes, "Map upload buffer");
    std::memcpy(mapped, words.data(), static_cast<size_t>(bytes));
    mcdr_dx12UnmapBuffer(buffer);
}

void push(mcdr_command_ctx* context, mcdr_object* constants, int32_t offset, mcdr_object* view) {
    const std::array<mcdr_binding_slot, 2> bindings{{
        {0, 0, constants, nullptr, offset, cbvStride},
        {1, 0, nullptr, view, 0, 0},
    }};
    require(mcdr_dx12PushDescriptors(context, bindings.data(), static_cast<int32_t>(bindings.size())) == 1,
        "Push graphics bindings");
}

void drawPixel(mcdr_command_ctx* context, int32_t column) {
    require(mcdr_dx12SetScissor(context, column, 0, 1, 1) == 1, "Set pixel scissor");
    require(mcdr_dx12Draw(context, 3, 1, 0, 0) == 1, "Draw pixel " + std::to_string(column));
}

void verify(mcdr_object* readback, const std::array<uint32_t, 5>& expected, size_t frame) {
    constexpr int64_t bytes = rowBytes + 4;
    int64_t mappedBytes = 0;
    const auto* mapped = static_cast<const uint8_t*>(mcdr_dx12MapBuffer(readback, 0, bytes, 1, 0, &mappedBytes));
    require(mapped != nullptr && mappedBytes >= bytes, "Map color readback");
    std::array<uint32_t, 5> pixels{};
    std::memcpy(pixels.data(), mapped, 4 * sizeof(uint32_t));
    std::memcpy(&pixels.back(), mapped + rowBytes, sizeof(uint32_t));
    mcdr_dx12UnmapBuffer(readback);
    if (pixels == expected) return;
    for (size_t index = 0; index < pixels.size(); ++index) {
        if (pixels[index] != expected[index]) {
            std::cerr << "Frame " << frame << ", pixel " << index << ": expected 0x"
                << std::hex << expected[index] << ", got 0x" << pixels[index] << std::dec << '\n';
        }
    }
    throw std::runtime_error("GPU pixel mismatch");
}
}

int main() {
    try {
        const auto vertex = probe::readShader("shaders/triangle-vs.hlsl");
        const auto pixel = probe::readShader("shaders/texture-ps.hlsl");
        const auto compute = probe::readShader("shaders/texture-cs.hlsl");
        const auto widePixel = probe::readShader("shaders/wide-texture-ps.hlsl");
        std::array<char, 8192> adapter{};
        require(mcdr_dx12CreateDevice(adapter.data(), static_cast<int32_t>(adapter.size())) > 0, "Create device");
        std::cout << adapter.data() << '\n';
        Gpu gpu;
        gpu.context = MCDR_D3D12_create_command_encoder();
        require(gpu.context != nullptr, "Create encoder");

        mcdr_color_target_desc color{};
        color.format = rgba8;
        color.writeMask = 15;
        const std::array<mcdr_pipeline_binding_desc, 2> bindings{{{0, 0}, {1, 0}}};
        mcdr_pipeline_desc pipeline{};
        pipeline.vsData = vertex.data();
        pipeline.vsLen = static_cast<int32_t>(vertex.size());
        pipeline.psData = pixel.data();
        pipeline.psLen = static_cast<int32_t>(pixel.size());
        pipeline.colorCount = 1;
        pipeline.colorTargets = &color;
        pipeline.topology = 4;
        pipeline.bindingCount = static_cast<int32_t>(bindings.size());
        pipeline.bindings = bindings.data();
        gpu.graphics = mcdr_dx12CreateGraphicsPipeline(&pipeline);
        require(gpu.graphics != nullptr, "Create graphics pipeline");
        std::array<mcdr_pipeline_binding_desc, 16> wideBindings{};
        for (uint8_t index = 0; index < 14; ++index) wideBindings[index] = {0, index};
        wideBindings[14] = {0, 37};
        wideBindings[15] = {1, 35};
        pipeline.psData = widePixel.data();
        pipeline.psLen = static_cast<int32_t>(widePixel.size());
        pipeline.bindingCount = static_cast<int32_t>(wideBindings.size());
        pipeline.bindings = wideBindings.data();
        auto* wide = mcdr_dx12CreateGraphicsPipeline(&pipeline);
        require(wide != nullptr, "Create pipeline with fifteen CBVs");

        const auto dxilSize = mcdr_dx12CompileShaderDxc(compute.data(), static_cast<int32_t>(compute.size()),
            "main", "cs_6_0", nullptr, 0);
        require(dxilSize > 0, "Get compute shader size");
        std::vector<uint8_t> dxil(static_cast<size_t>(dxilSize));
        require(mcdr_dx12CompileShaderDxc(compute.data(), static_cast<int32_t>(compute.size()),
            "main", "cs_6_0", dxil.data(), dxilSize) == dxilSize, "Compile compute shader");
        auto* computePipeline = gpu.retain(mcdr_dx12CreateComputePipelineShadingRate(dxil.data(), dxilSize));

        constexpr std::array<uint32_t, 2> red{48, 208};
        constexpr std::array<uint32_t, 3> green{32, 96, 192};
        auto* constants = gpu.retain(mcdr_dx12CreateBuffer(mapWrite, 3 * cbvStride));
        std::array<uint32_t, 3 * cbvStride / sizeof(uint32_t)> constantWords{};
        for (size_t index = 0; index < green.size(); ++index) {
            constantWords[index * cbvStride / sizeof(uint32_t)] = green[index];
        }
        writeWords(constants, constantWords);
        auto* upload = gpu.retain(mcdr_dx12CreateBuffer(bufferUpload, 2 * uploadStride));
        std::array<uint32_t, 2 * uploadStride / sizeof(uint32_t)> texels{};
        texels[0] = 0xff000000u | red[0];
        texels[uploadStride / sizeof(uint32_t)] = 0xff000000u | red[1];
        writeWords(upload, texels);

        std::array<mcdr_object*, 2> textures{};
        std::array<mcdr_object*, 2> views{};
        gpu.begin();
        for (size_t index = 0; index < textures.size(); ++index) {
            textures[index] = gpu.retain(mcdr_dx12CreateTexture(textureBinding | textureCopyDestination,
                rgba8, 1, 1, 1, 1));
            require(mcdr_dx12CopyBufferToTextureChecked(gpu.context, upload, static_cast<int64_t>(index) * uploadStride,
                1, 1, textures[index], 0, 0, 0, 0, 1, 1) == 1, "Upload texture pixel");
            views[index] = gpu.retain(mcdr_dx12CreateTextureView(textures[index], 0, 1));
        }
        gpu.wait(gpu.submit());

        std::array<mcdr_object*, growthViews> distinctViews{};
        for (size_t index = 0; index < distinctViews.size(); ++index) {
            distinctViews[index] = gpu.retain(mcdr_dx12CreateTextureView(textures[index % 2], 0, 1));
        }

        std::array<mcdr_object*, frameCount> readbacks{};
        std::array<uint64_t, frameCount> fences{};
        for (size_t frame = 0; frame < frameCount; ++frame) {
            auto* colorTarget = gpu.retain(mcdr_dx12CreateTexture(renderAttachment | textureCopySource,
                rgba8, width, 1, 1, 1));
            auto* computeTarget = gpu.retain(mcdr_dx12CreateTexture(storageBinding | textureCopySource,
                rgba8, 1, 1, 1, 1));
            readbacks[frame] = gpu.retain(mcdr_dx12CreateBuffer(bufferReadback, rowBytes + 4));
            const size_t first = frame % 2;
            constexpr int32_t mip = 0;
            constexpr int32_t clear = 1;
            constexpr std::array<float, 4> clearColor{};

            gpu.begin();
            mcdr_dx12BeginRenderPass(gpu.context, &colorTarget, 1, &mip, &clear, clearColor.data(),
                nullptr, 0, 0, 0.0, 0, 0, width, 1);
            require(mcdr_dx12SetPipeline(gpu.context, gpu.graphics, 0) == 1, "Bind graphics pipeline");
            push(gpu.context, constants, 0, views[first]);
            drawPixel(gpu.context, 0);

            if (frame == 0) {
                for (auto* view : distinctViews) push(gpu.context, constants, 0, view);
            }
            push(gpu.context, constants, cbvStride, views[1 - first]);
            drawPixel(gpu.context, 1);
            require(mcdr_dx12SetPipeline(gpu.context, wide, 0) == 1, "Bind wide layout");
            std::array<mcdr_binding_slot, 16> widePacket{};
            for (size_t index = 0; index < 14; ++index)
                widePacket[index] = {0, 0, constants, nullptr, 0, cbvStride};
            widePacket[14] = {0, 0, constants, nullptr, cbvStride, cbvStride};
            widePacket[15] = {1, 0, nullptr, views[1 - first], 0, 0};
            require(mcdr_dx12PushDescriptors(gpu.context, widePacket.data(), 16) == 1, "Push wide bindings");
            drawPixel(gpu.context, 3);
            require(mcdr_dx12SetPipeline(gpu.context, gpu.graphics, 0) == 1, "Restore original layout");
            push(gpu.context, constants, 2 * cbvStride, views[first]);
            const int32_t alpha = 255;
            require(mcdr_dx12DispatchComputeTexture3(gpu.context, computePipeline, views[first], views[1 - first],
                views[first], computeTarget, &alpha, 1, 1, 1, 1) == 1,
                "Dispatch compute between graphics binds and draw");
            alignas(8) const std::array<uint32_t, 12> commands{{
                MCDR_PASS_SCISSOR_V1, 16, 2, 0, 1, 1,
                MCDR_PASS_DRAW_V1, 16, 3, 1, 0, 0
            }};
            require(mcdr_dx12ReplayRenderPassV1(gpu.context, commands.data(), sizeof(commands),
                MCDR_PASS_END_V1, nullptr) == 1, "Replay scissor and draw, close pass");
            mcdr_dx12CopyTextureToBuffer(gpu.context, colorTarget, 0, 0, 0, 0, width, 1, readbacks[frame], 0);
            mcdr_dx12CopyTextureToBuffer(gpu.context, computeTarget, 0, 0, 0, 0, 1, 1, readbacks[frame], rowBytes);
            fences[frame] = gpu.submit();
        }

        gpu.wait(fences.back());
        for (size_t frame = 0; frame < frameCount; ++frame) {
            const size_t first = frame % 2;
            verify(readbacks[frame], {0xff000000u | (green[0] << 8) | red[first],
                0xff000000u | (green[1] << 8) | red[1 - first],
                0xff000000u | (green[2] << 8) | red[first], 0xff000000u | (green[1] << 8) | red[1 - first],
                0xff000000u | (red[first] << 16) | (red[1 - first] << 8) | red[first]}, frame);
        }

        mcdr_dx12DestroyCommandEncoder(gpu.context);
        mcdr_dx12DestroyPipeline(gpu.graphics);
        mcdr_dx12DestroyPipeline(wide);
        for (auto resource = gpu.resources.rbegin(); resource != gpu.resources.rend(); ++resource) {
            mcdr_dx12DestroyResource(*resource);
        }
        mcdr_dx12DestroyDevice();
        std::cout << "PASS " << frameCount << " A/B/A frames, graphics and compute pixels exact, fences "
            << fences.front() << '-' << fences.back() << '\n';
    } catch (const std::exception& error) {
        std::cerr << error.what() << std::endl;
        std::quick_exit(EXIT_FAILURE);
    }
}
