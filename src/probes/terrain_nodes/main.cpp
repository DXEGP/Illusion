#include "mcdr_abi.h"

#include <algorithm>
#include <array>
#include <cstdint>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <iomanip>
#include <numeric>
#include <set>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
namespace fs = std::filesystem;
using Words = std::vector<uint32_t>;
using Work = std::pair<uint32_t, uint32_t>;
constexpr uint32_t canary = 0xa57c39e1u;

std::string lastError() {
    std::array<char, 16384> message{};
    mcdrLastError(message.data(), static_cast<int32_t>(message.size()));
    return message.data();
}

void require(bool success, const std::string& operation) {
    if (!success) throw std::runtime_error(operation + ": " + lastError());
}

std::string readText(const fs::path& path) {
    std::ifstream input(path, std::ios::binary);
    require(input.good(), "Read " + path.string());
    return {std::istreambuf_iterator<char>(input), std::istreambuf_iterator<char>()};
}

std::vector<uint8_t> compile(const std::string& source, const char* entry,
                           const char* profile, const fs::path& path) {
    const auto size = mcdr_dx12CompileShaderDxc(source.data(), static_cast<int32_t>(source.size()),
        entry, profile, nullptr, 0);
    require(size > 0, "Compile size " + path.string());
    std::vector<uint8_t> bytes(static_cast<size_t>(size));
    require(mcdr_dx12CompileShaderDxc(source.data(), static_cast<int32_t>(source.size()), entry,
        profile, bytes.data(), size) == size, "Compile " + path.string());
    std::ofstream output(path, std::ios::binary);
    output.write(reinterpret_cast<const char*>(bytes.data()), size);
    require(output.good(), "Write " + path.string());
    return bytes;
}

struct DeviceRun {
    mcdr_command_ctx* context = nullptr;
    std::vector<mcdr_object*> buffers;
    std::vector<void*> programs;
    std::vector<mcdr_query_pool*> queryPools;
    uint64_t pendingFence = 0;
    uint64_t completedFence = 0;
    uint64_t recordingOrdinal = 0;

    ~DeviceRun() {
        if (pendingFence != 0) return;
        if (context) mcdr_dx12DestroyCommandEncoder(context);
        for (auto* pool : queryPools) mcdr_dx12DestroyQueryPool(pool);
        for (auto* program : programs) mcdr_dx12DestroyWorkGraph(program);
        for (auto* buffer : buffers) mcdr_dx12DestroyResource(buffer);
    }

    mcdr_object* createBuffer(int32_t usage, const Words& words) {
        const auto bytes = static_cast<int64_t>(words.size() * sizeof(uint32_t));
        auto* buffer = mcdr_dx12CreateBuffer(usage, bytes);
        require(buffer != nullptr, "Create buffer");
        buffers.push_back(buffer);
        if ((usage & 2) != 0) {
            int64_t mappedBytes = 0;
            auto* mapped = mcdr_dx12MapBuffer(buffer, 0, bytes, 0, 1, &mappedBytes);
            require(mapped != nullptr && mappedBytes >= bytes, "Map upload");
            std::memcpy(mapped, words.data(), static_cast<size_t>(bytes));
            mcdr_dx12UnmapBuffer(buffer);
        }
        return buffer;
    }

    void* createProgram(const std::vector<uint8_t>& dxil, const char* name, const char* entry,
                        uint32_t recordBytes, const std::vector<uint32_t>& bindings) {
        auto* program = mcdr_dx12CreateWorkGraph(1, dxil.data(), static_cast<int32_t>(dxil.size()),
            name, entry, recordBytes, bindings.data(), static_cast<uint32_t>(bindings.size() / 3),
            512ull * 1024 * 1024);
        require(program != nullptr, std::string("Create graph ") + name);
        programs.push_back(program);
        return program;
    }

    void begin() {
        if (!context) context = MCDR_D3D12_create_command_encoder();
        require(context != nullptr, "Create context");
        mcdr_dx12BeginCommandList(context);
        require(mcdr_dx12IsListOpen(context) == 1, "Begin recording");
        ++recordingOrdinal;
    }

    void submitAndWait() {
        pendingFence = mcdr_dx12Submit(context);
        require(pendingFence != 0, "Submit");
        require(mcdr_dx12WaitForFence(context, pendingFence, 60'000'000'000LL) == 1, "Wait fence");
        completedFence = pendingFence;
        pendingFence = 0;
    }

    Words read(mcdr_object* buffer, size_t words) {
        const auto bytes = static_cast<int64_t>(words * sizeof(uint32_t));
        int64_t mappedBytes = 0;
        auto* mapped = mcdr_dx12MapBuffer(buffer, 0, bytes, 1, 0, &mappedBytes);
        require(mapped != nullptr && mappedBytes >= bytes, "Map results");
        Words result(words);
        std::memcpy(result.data(), mapped, static_cast<size_t>(bytes));
        mcdr_dx12UnmapBuffer(buffer);
        return result;
    }
};

void checkTerrainPageRelocation() {
    DeviceRun migration;
    DeviceRun oldFrame;
    constexpr int64_t vertexBytes = 20;
    constexpr int64_t sourceOffset = 17 * vertexBytes;
    constexpr int64_t destinationOffset = 31 * vertexBytes;
    constexpr int64_t copiedBytes = 3 * vertexBytes;
    constexpr int64_t pageBytes = 64 * vertexBytes;
    constexpr auto pageWords = static_cast<size_t>(pageBytes / sizeof(uint32_t));
    constexpr auto sourceWord = static_cast<size_t>(sourceOffset / sizeof(uint32_t));
    constexpr auto destinationWord = static_cast<size_t>(destinationOffset / sizeof(uint32_t));
    constexpr auto copiedWords = static_cast<size_t>(copiedBytes / sizeof(uint32_t));
    Words sourceBefore(pageWords), destinationBefore(pageWords);
    std::iota(sourceBefore.begin(), sourceBefore.end(), 0x12340000u);
    std::iota(destinationBefore.begin(), destinationBefore.end(), 0x98760000u);
    auto* uploadSource = migration.createBuffer(2 | 4, sourceBefore);
    auto* uploadDestination = migration.createBuffer(2 | 4, destinationBefore);
    auto* source = migration.createBuffer(4 | 8, sourceBefore);
    auto* destination = migration.createBuffer(4 | 8, destinationBefore);
    auto* oldReadback = oldFrame.createBuffer(1 | 8, sourceBefore);
    auto* newReadback = migration.createBuffer(1 | 8, destinationBefore);

    migration.begin();
    require(mcdr_dx12CopyBufferChecked(migration.context, uploadSource, 0, source, 0, pageBytes) == 1,
        "Initialize source page");
    require(mcdr_dx12CopyBufferChecked(migration.context, uploadDestination, 0, destination, 0, pageBytes) == 1,
        "Initialize destination page");
    migration.submitAndWait();
    const auto uploadFence = migration.completedFence;

    oldFrame.begin();
    require(mcdr_dx12CopyBufferChecked(oldFrame.context, source, 0, oldReadback, 0, pageBytes) == 1,
        "Record old frame against source page");
    migration.begin();
    require(mcdr_dx12CopyBufferChecked(migration.context, source, sourceOffset, destination, destinationOffset, copiedBytes) == 1,
        "Relocate three compressed vertices");
    migration.submitAndWait();
    const auto copyFence = migration.completedFence;
    require(copyFence == uploadFence + 1, "Relocation fence follows upload fence");
    require(mcdr_dx12IsListOpen(oldFrame.context) == 1, "Old frame remains recorded across relocation");
    mcdr_dx12DestroyResource(source);
    std::erase(migration.buffers, source);

    migration.begin();
    require(mcdr_dx12CopyBufferChecked(migration.context, destination, 0, newReadback, 0, pageBytes) == 1,
        "Record new frame against relocated page");
    migration.submitAndWait();
    const auto newFence = migration.completedFence;
    require(newFence == copyFence + 1, "New frame fence follows relocation fence");
    oldFrame.submitAndWait();
    require(oldFrame.completedFence == 1, "Old frame completes on its own encoder fence");

    const auto oldWords = oldFrame.read(oldReadback, pageWords);
    const auto newWords = migration.read(newReadback, pageWords);
    require(oldWords == sourceBefore, "Old frame sees original payload and both source canary ranges");
    require(std::equal(newWords.begin(), newWords.begin() + destinationWord, destinationBefore.begin()),
        "Destination canary before relocated range");
    require(std::equal(newWords.begin() + destinationWord, newWords.begin() + destinationWord + copiedWords,
        sourceBefore.begin() + sourceWord), "New frame sees exact relocated compressed vertices");
    require(std::equal(newWords.begin() + destinationWord + copiedWords, newWords.end(),
        destinationBefore.begin() + destinationWord + copiedWords), "Destination canary after relocated range");
    std::cout << "PASS terrain relocation " << sourceOffset << " -> " << destinationOffset << " bytes=" << copiedBytes
        << " upload/copy/new fences=" << uploadFence << '/' << copyFence << '/' << newFence
        << " old frame fence=" << oldFrame.completedFence << " payloads and both canary ranges exact\n";
}

struct Section {
    uint32_t count;
    int32_t x;
    bool sectionBounds;
    std::vector<uint32_t> directions;
    std::vector<bool> expectedCull;
};

struct Case {
    std::string name;
    std::vector<Section> sections;
    uint32_t capacity;
    uint32_t cullEnabled;
};

struct Input {
    Words candidates;
    Words atlas;
    std::set<Work> expected;
};

Input buildInput(const Case& test, uint32_t backfaceCull) {
    Input input;
    uint32_t descriptor = 3;
    input.atlas.resize(descriptor * 4, canary);
    for (uint32_t section = 0; section < test.sections.size(); ++section) {
        const auto& spec = test.sections[section];
        const std::array<uint32_t, 10> candidate{100u + section, 200u + section, descriptor,
            spec.count, static_cast<uint32_t>(spec.x), 0u, 0u, 300u + section, 400u + section,
            spec.sectionBounds ? 1u : 0u};
        input.candidates.insert(input.candidates.end(), candidate.begin(), candidate.end());
        for (uint32_t index = 0; index < spec.count; ++index) {
            const auto direction = spec.directions[index % spec.directions.size()];
            input.atlas.insert(input.atlas.end(), {0u, 0x00ffffffu | (direction << 24u),
                canary, canary});
            const bool alive = test.cullEnabled == 0 ||
                (spec.x == 10 && backfaceCull == 0) ||
                spec.expectedCull[index % spec.expectedCull.size()];
            if (alive) input.expected.emplace(descriptor + index, section);
        }
        descriptor += spec.count;
    }
    return input;
}

std::set<Work> checkVisibleWork(const Case& test, const Input& input, const Words& initial,
    const Words& result, const std::string& label) {
    require(result[0] == input.expected.size(), label + " actual count");
    require(result[1] == (input.expected.size() > test.capacity ? 1u : 0u), label + " overflow");
    require(std::equal(result.begin() + 2, result.begin() + 8, initial.begin() + 2), label + " header");
    for (size_t section = 0; section < test.sections.size(); ++section) {
        require(std::equal(result.begin() + 8 + section * 8, result.begin() + 16 + section * 8,
            input.candidates.begin() + section * 10), label + " section table=" + std::to_string(section));
    }
    std::set<Work> actual;
    const auto written = std::min<size_t>(input.expected.size(), test.capacity);
    const auto workBase = 8 + test.sections.size() * 8;
    for (size_t index = 0; index < written; ++index) {
        const Work work{result[workBase + index * 2], result[workBase + index * 2 + 1]};
        require(input.expected.contains(work), label + " unexpected work");
        require(actual.insert(work).second, label + " duplicate work");
    }
    if (input.expected.size() <= test.capacity) require(actual == input.expected, label + " visible set");
    for (size_t index = workBase + written * 2; index < result.size(); ++index)
        require(result[index] == canary, label + " output canary word=" + std::to_string(index));
    std::cout << "PASS " << label << " count=" << result[0] << " overflow=" << result[1]
        << " written=" << written << " sectionTable=exact unique=1 canary=unchanged\n";
    return actual;
}

Words visibilityInitial(const Case& test) {
    Words initial(8 + test.sections.size() * 8 + test.capacity * 2 + 16, canary);
    std::fill_n(initial.begin(), 8, 0u);
    initial[2] = static_cast<uint32_t>(test.sections.size());
    initial[3] = test.capacity;
    return initial;
}

std::set<Work> dispatchCase(DeviceRun& gpu, void* program, const Case& test,
                            uint32_t backfaceCull, const std::string& version) {
    const auto input = buildInput(test, backfaceCull);
    Words globals(64, 0u);
    globals[0] = test.capacity;
    globals[1] = test.cullEnabled;
    globals[2] = static_cast<uint32_t>(test.sections.size());
    const auto initial = visibilityInitial(test);
    auto* constants = gpu.createBuffer(2 | 4, globals);
    auto* candidates = gpu.createBuffer(2 | 4, input.candidates);
    auto* atlas = gpu.createBuffer(2 | 4, input.atlas);
    auto* upload = gpu.createBuffer(2 | 4, initial);
    auto* output = gpu.createBuffer(1024 | 4 | 8, initial);
    auto* readback = gpu.createBuffer(1 | 8, initial);
    const auto outputBytes = static_cast<uint64_t>(initial.size() * 4);
    const std::array<mcdr_object*, 4> bindings{constants, candidates, atlas, output};
    const std::array<uint64_t, 4> offsets{};
    const std::array<uint64_t, 4> lengths{globals.size() * 4, input.candidates.size() * 4,
        input.atlas.size() * 4, outputBytes};
    alignas(16) const std::array<uint32_t, 4> record{
        (static_cast<uint32_t>(test.sections.size()) + 63u) / 64u, 1u, 1u,
        static_cast<uint32_t>(test.sections.size())};
    gpu.begin();
    require(mcdr_dx12CopyBufferChecked(gpu.context, upload, 0, output, 0, outputBytes) == 1,
        "Initialize output");
    require(mcdr_dx12DispatchWorkGraph(gpu.context, program, record.data(), 1, 16,
        bindings.data(), offsets.data(), lengths.data(), 4) == 1, "Dispatch " + test.name);
    require(mcdr_dx12CopyBufferChecked(gpu.context, output, 0, readback, 0, outputBytes) == 1,
        "Copy results");
    gpu.submitAndWait();
    const auto result = gpu.read(readback, initial.size());
    const auto label = version + "/backface=" + std::to_string(backfaceCull) + "/" + test.name;
    return checkVisibleWork(test, input, initial, result, label);
}

std::string shaderPrefix(uint32_t backfaceCull) {
    return "#define TERRAIN_CAMERA_BLOCK int3(0,0,0)\n"
        "#define TERRAIN_CAMERA_OFFSET float3(0,0,0)\n"
        "#define TERRAIN_MODEL_VIEW float4x4(1,0,0,0,0,1,0,0,0,0,1,0,0,0,0,1)\n"
        "#define TERRAIN_PROJECTION float4x4(0.025,0,0,0,0,0.025,0,0,0,0,1,0,0,0,0,1)\n"
        "#define TERRAIN_BACKFACE_CULL " + std::to_string(backfaceCull) + "\n";
}

void checkGroupedPages(DeviceRun& gpu, const std::string& shader, const fs::path& reports) {
    const std::array<Case, 4> cases{{
        {"mixed", {{65, 10, false, {2, 1}, {true, false}}}, 40, 1},
        {"culled", {{65, 10, false, {1}, {false}}}, 70, 1},
        {"overflow", {{0, 0, false, {2}, {true}}, {65, 10, false, {2}, {true}}}, 31, 1},
        {"tail", std::vector<Section>(65, {1, 10, true, {2}, {true}}), 65, 1},
    }};
    struct Page {
        Input input;
        Words initial;
        mcdr_object* upload;
        mcdr_object* visible;
        mcdr_object* readback;
    };
    std::array<Page, 4> pages;
    Words globals(64, 0u);
    globals[1] = 1;
    auto* constants = gpu.createBuffer(2 | 4, globals);
    std::vector<mcdr_object*> buffers{constants};
    std::vector<uint64_t> lengths{globals.size() * 4};
    std::vector<uint32_t> bindings{0, 8, 0};
    for (uint32_t slot = 0; slot < pages.size(); ++slot) {
        auto& page = pages[slot];
        page.input = buildInput(cases[slot], 1);
        page.initial = visibilityInitial(cases[slot]);
        page.upload = gpu.createBuffer(2 | 4, page.initial);
        page.visible = gpu.createBuffer(1024 | 4 | 8, page.initial);
        page.readback = gpu.createBuffer(1 | 8, page.initial);
        buffers.insert(buffers.end(), {gpu.createBuffer(2 | 4, page.input.candidates),
            gpu.createBuffer(2 | 4, page.input.atlas), page.visible});
        lengths.insert(lengths.end(), {page.input.candidates.size() * 4, page.input.atlas.size() * 4,
            page.initial.size() * 4});
        bindings.insert(bindings.end(), {1, 15, slot, 1, 16, slot, 2, 0, slot});
    }
    const std::vector<uint64_t> offsets(buffers.size(), 0u);
    constexpr std::array<std::pair<uint32_t, uint32_t>, 5> variants{{
        {1, 1}, {2, 2}, {3, 3}, {4, 4}, {4, 2},
    }};
    for (const auto& [slots, recordCount] : variants) {
        const auto source = "#define TERRAIN_BATCH_SLOTS " + std::to_string(slots) + "\n" + shaderPrefix(1) + shader;
        const auto dxil = compile(source, "", "lib_6_9", reports / ("grouped-" + std::to_string(slots) + ".dxil"));
        const uint32_t bindingCount = 1 + slots * 3;
        auto* program = gpu.createProgram(dxil, "Terrain", "SectionEntry", 32,
            {bindings.begin(), bindings.begin() + bindingCount * 3});
        gpu.begin();
        for (uint32_t slot = 0; slot < slots; ++slot) {
            const auto& page = pages[slot];
            require(mcdr_dx12CopyBufferChecked(gpu.context, page.upload, 0, page.visible, 0,
                page.initial.size() * 4) == 1, "Initialize grouped visibility");
        }
        alignas(16) std::array<std::array<uint32_t, 8>, 4> records{};
        for (uint32_t i = 0; i < recordCount; ++i) {
            const auto slot = (i + slots - 1) % slots;
            const auto sectionCount = static_cast<uint32_t>(cases[slot].sections.size());
            records[i] = {(sectionCount + 63) / 64, 1, 1, sectionCount, cases[slot].capacity, slot, 0, 0};
        }
        require(mcdr_dx12DispatchWorkGraph(gpu.context, program, records.data(), recordCount, 32,
            buffers.data(), offsets.data(), lengths.data(), bindingCount) == 1, "Dispatch grouped visibility");
        for (uint32_t slot = 0; slot < slots; ++slot) {
            const auto& page = pages[slot];
            require(mcdr_dx12CopyBufferChecked(gpu.context, page.visible, 0, page.readback, 0,
                page.initial.size() * 4) == 1, "Copy grouped visibility");
        }
        gpu.submitAndWait();
        for (uint32_t slot = 0; slot < slots; ++slot) {
            const auto& page = pages[slot];
            const auto result = gpu.read(page.readback, page.initial.size());
            if (slot == slots - 1 || slot + 1 < recordCount) {
                checkVisibleWork(cases[slot], page.input, page.initial, result,
                    "grouped/" + std::to_string(recordCount) + "of" + std::to_string(slots) + "/" + cases[slot].name);
            } else {
                require(result == page.initial, "Inactive grouped page remains untouched");
            }
        }
    }
}

void checkPageTable(const std::string& shader, const fs::path& args, const fs::path& reports) {
    DeviceRun gpu;
    const auto nodes = compile("#define TERRAIN_PAGE_TABLE 1\n#define TERRAIN_HIZ 1\n" + shaderPrefix(1) + shader,
        "", "lib_6_9", reports / "page-table-hiz.dxil");
    const auto arguments = readText(args);
    const auto initialize = compile(arguments, "InitializeTerrain", "cs_6_9", reports / "page-table-init.dxil");
    const auto finalize = compile(arguments + R"(
[numthreads(64, 1, 1)]
void ValidatePageVisibility(uint3 thread : SV_DispatchThreadID) {
    if (thread.x == 0u) {
        uint meshlets = asuint(terrainVrsBand.x);
        uint x = asuint(terrainVrsBand.y);
        for (uint i = 0u; i < terrainSectionCount; ++i) {
            uint base = 32u + 32u * i;
            uint4 stream = terrainVisible.Load4(base);
            uint4 origin = terrainVisible.Load4(base + 16u);
            if (any(stream != uint4(terrainReserved + i, 200u + i, 3u + meshlets * i, meshlets))
                || any(origin != uint4(x, 0u, 0u, 300u + i))) {
                uint ignored;
                terrainVisible.InterlockedOr(4u, 8u, ignored);
            }
        }
    }
    FinalizeTerrainArguments(thread);
}
)", "ValidatePageVisibility", "cs_6_9", reports / "page-table-validate.dxil");
    const auto reduce = compile(readText(args.parent_path() / "terrain_depth_pyramid.hlsl"),
        "ReduceTerrainDepthMips", "cs_6_9", reports / "page-table-reduce.dxil");
    auto* program = mcdr_dx12CreateTerrainWorkGraphV4(nodes.data(), static_cast<int>(nodes.size()),
        initialize.data(), static_cast<int>(initialize.size()), finalize.data(), static_cast<int>(finalize.size()),
        nullptr, 0, 1u << 24, reduce.data(), static_cast<int>(reduce.size()));
    require(program != nullptr, "Create terrain page table program");
    constexpr uint32_t pageCount = 9;
    constexpr uint32_t bindingCount = 3;
    constexpr int width = 63, height = 37;
    auto* depth = mcdr_dx12CreateTexture(15, 51, width, height, 1, 1);
    require(depth != nullptr, "Create page table D32");
    gpu.buffers.push_back(depth);
    auto* readback = gpu.createBuffer(1 | 8, Words(2 * pageCount));
    std::array<void*, bindingCount * pageCount> buffers{};
    const std::array<uint64_t, bindingCount * pageCount> offsets{};
    std::array<uint64_t, bindingCount * pageCount> lengths{};
    std::array<uint32_t, pageCount> sectionCounts{}, capacities{};
    Words expected(2 * pageCount);
    for (uint32_t page = 0; page < pageCount; ++page) {
        const uint32_t sections = page == 6 ? 65u : page % 3u + 1u;
        const uint32_t meshlets = page == 6 ? 1u : page + 1u;
        const bool usesDepth = page == 7u || page == 8u;
        const uint32_t x = usesDepth ? 0u : 10u;
        const uint32_t direction = page == 2u ? 1u : usesDepth ? 64u : 2u;
        const uint32_t count = sections * meshlets;
        const uint32_t capacity = page == 4u ? count - 1u : count;
        const uint32_t tag = 1024u * (page + 1u);
        const Case spec{"page " + std::to_string(page), std::vector<Section>(sections,
            {meshlets, static_cast<int32_t>(x), false, {direction}, {direction != 1u}}), capacity, 1};
        auto input = buildInput(spec, 1);
        for (uint32_t section = 0; section < sections; ++section) {
            input.candidates[section * 10u] = tag + section;
        }
        if (usesDepth) {
            // Reversed depth tests against the same pyramid with meshlets at two different depths.
            const auto z = (page == 7u ? 8u : 15u) << 16u;
            for (size_t word = 12; word < input.atlas.size(); word += 4) {
                input.atlas[word] = z;
                input.atlas[word + 1] = z | 0xffffu | (64u << 24u);
            }
        }
        Words globals(64, 0u);
        globals[0] = capacity;
        globals[1] = 1u;
        globals[2] = sections;
        globals[3] = tag;
        globals[4] = meshlets;
        globals[5] = x;
        sectionCounts[page] = sections;
        capacities[page] = capacity;
        const auto binding = page * bindingCount;
        buffers[binding] = gpu.createBuffer(2 | 4, globals);
        buffers[binding + 1] = gpu.createBuffer(2 | 4, input.candidates);
        buffers[binding + 2] = gpu.createBuffer(2 | 4, input.atlas);
        lengths[binding] = globals.size() * 4u;
        lengths[binding + 1] = input.candidates.size() * 4u;
        lengths[binding + 2] = input.atlas.size() * 4u;
        expected[page * 2] = page == 7u ? 0u : static_cast<uint32_t>(input.expected.size());
        expected[page * 2 + 1] = expected[page * 2] > capacity ? 3u : 0u;
    }
    gpu.begin();
    mcdr_vanilla_frame_input frame{};
    frame.schemaVersion = MCDR_VANILLA_FRAME_SCHEMA_VERSION;
    frame.structSize = sizeof(frame);
    frame.identity = {1, 1, 1, 1};
    frame.historyGeneration = 1;
    frame.renderWidth = frame.displayWidth = width;
    frame.renderHeight = frame.displayHeight = height;
    frame.preExposure = frame.viewSpaceToMeters = 1;
    frame.motionConvention = frame.depthConvention = frame.colorEncoding = 1;
    frame.settings.renderScalePercent = 100;
    frame.settings.jitterSamples = 1;
    require(mcdr_dx12VanillaBeginFrame(gpu.context, &frame) == 1, "Begin page table frame");
    mcdr_dx12BeginRenderPass(gpu.context, nullptr, 0, nullptr, nullptr, nullptr,
        depth, 0, 1, 0.9, 0, 0, width, height);
    std::array<void*, pageCount> batches{};
    require(mcdr_dx12PrepareTerrainWorkGraphLayer(gpu.context, program, buffers.data(), offsets.data(),
        lengths.data(), bindingCount, sectionCounts.data(), capacities.data(), pageCount, 1, batches.data()) == 1,
        "Dispatch nine terrain pages");
    for (uint32_t page = 0; page < pageCount; ++page) {
        require(batches[page] != nullptr, "Return terrain page " + std::to_string(page));
        require(mcdr_dx12CopyTerrainVisibilityCounts(gpu.context, batches[page], readback, page * 8u) == 1,
            "Read verified page " + std::to_string(page));
        mcdr_dx12DestroyTerrainBatch(batches[page]);
    }
    mcdr_dx12EndRenderPass(gpu.context);
    gpu.submitAndWait();
    const auto results = gpu.read(readback, expected.size());
    for (uint32_t page = 0; page < pageCount; ++page) {
        const auto offset = page * 2u;
        require(results[offset] == expected[offset] && results[offset + 1] == expected[offset + 1],
            "Page " + std::to_string(page) + " visibility/errors "
                + std::to_string(results[offset]) + "/" + std::to_string(results[offset + 1])
                + ", expected " + std::to_string(expected[offset]) + "/" + std::to_string(expected[offset + 1]));
    }
    mcdr_dx12DestroyTerrainWorkGraph(program);
    std::cout << "PASS one terrain graph dispatch for nine pages: counts, overflow, section tables and Hi-Z\n";
}

void checkDepthPyramid(DeviceRun& gpu, const fs::path& shader, const fs::path& args, const fs::path& reports) {
    const auto source = std::string("#define TERRAIN_HIZ 1\n") + shaderPrefix(0) + readText(shader);
    const auto nodes = compile(source, "", "lib_6_9", reports / "hiz-terrain.dxil");
    const auto argumentSource = readText(args);
    const auto initialize = compile(argumentSource, "InitializeTerrain", "cs_6_9", reports / "hiz-init.dxil");
    const auto finalize = compile(argumentSource, "FinalizeTerrainArguments", "cs_6_9", reports / "hiz-finalize.dxil");
    const auto reduce = compile(readText(shader.parent_path() / "terrain_depth_pyramid.hlsl"), "ReduceTerrainDepth", "cs_6_9", reports / "hiz-reduce.dxil");
    const auto grouped = compile("#define TERRAIN_BATCH_SLOTS 4\n" + source, "", "lib_6_9",
        reports / "hiz-grouped-terrain.dxil");
    auto* program = mcdr_dx12CreateTerrainWorkGraphV2(nodes.data(), static_cast<int>(nodes.size()), initialize.data(),
        static_cast<int>(initialize.size()), finalize.data(), static_cast<int>(finalize.size()), nullptr, 0, 1u << 24,
        reduce.data(), static_cast<int>(reduce.size()));
    require(program != nullptr, "Create Hi-Z terrain program");
    auto* groupedProgram = mcdr_dx12CreateTerrainWorkGraphV3(grouped.data(), static_cast<int>(grouped.size()),
        initialize.data(), static_cast<int>(initialize.size()), finalize.data(), static_cast<int>(finalize.size()),
        nullptr, 0, 1u << 24, reduce.data(), static_cast<int>(reduce.size()));
    require(groupedProgram != nullptr, "Create grouped Hi-Z terrain program");
    constexpr int w=63, h=37;
    auto* depth = mcdr_dx12CreateTexture(15, 51, w, h, 1, 1);
    require(depth != nullptr, "Create D32"); gpu.buffers.push_back(depth);
    Words globals(64,0); globals[0]=1; globals[1]=1; globals[2]=1;
    auto* constants=gpu.createBuffer(2|4,globals);
    auto* sections=gpu.createBuffer(2|4,{0,0,0,1,0,0,0,0,0,0});
    // Quantized z=8 gives a reversed depth of 8/15.9375; distinct X/Y extents cover multiple pixels.
    auto* atlas=gpu.createBuffer(2|4,{(8u<<16), (8u<<16)|0xffffu|(64u<<24),0,0});
    auto* readback=gpu.createBuffer(1|8,Words(24));
    std::array<void*,3> buffers{constants,sections,atlas};
    const std::array<uint64_t,3> offsets{},lengths{256,40,16};
    gpu.begin();
    mcdr_vanilla_frame_input frame{};
    frame.schemaVersion=MCDR_VANILLA_FRAME_SCHEMA_VERSION; frame.structSize=sizeof(frame);
    frame.identity={1,1,1,1}; frame.historyGeneration=1;
    frame.renderWidth=frame.displayWidth=w; frame.renderHeight=frame.displayHeight=h;
    frame.preExposure=frame.viewSpaceToMeters=1; frame.motionConvention=frame.depthConvention=frame.colorEncoding=1;
    frame.settings.renderScalePercent=100; frame.settings.jitterSamples=1;
    require(mcdr_dx12VanillaBeginFrame(gpu.context,&frame)==1,"Begin Hi-Z frame");
    auto sample=[&](unsigned n, double z, bool hole, uint64_t scope, bool repeatBatch = false) {
        mcdr_dx12BeginRenderPass(gpu.context,nullptr,0,nullptr,nullptr,nullptr,depth,0,1,z,0,0,w,h);
        if(hole) mcdr_dx12ClearDepthTextureRegion(gpu.context,depth,0.0,35,16,1,1);
        void* batch=mcdr_dx12PrepareTerrainWorkGraphV2(gpu.context,program,buffers.data(),offsets.data(),lengths.data(),3,1,1,scope);
        require(batch!=nullptr,"Prepare terrain with depth");
        require(mcdr_dx12CopyTerrainVisibilityCounts(gpu.context,batch,readback,n*8)==1,"Read terrain counts");
        mcdr_dx12DestroyTerrainBatch(batch);
        if (repeatBatch) {
            batch=mcdr_dx12PrepareTerrainWorkGraphV2(gpu.context,program,buffers.data(),offsets.data(),lengths.data(),3,1,1,scope);
            require(batch != nullptr, "Reuse Hi-Z within layer");
            require(mcdr_dx12CopyTerrainVisibilityCounts(gpu.context,batch,readback,7*8)==1,"Read reused depth result");
            mcdr_dx12DestroyTerrainBatch(batch);
        }
        mcdr_dx12EndRenderPass(gpu.context);
    };
    sample(0,0.9,false,1,true); sample(1,0.9,true,2); sample(2,0.1,false,3);
    sample(3,8.0/15.9375,false,4); sample(4,0.9,false,0);
    auto* crossing = gpu.createBuffer(2|4,{0u,(255u<<16)|0xffffu|(64u<<24),0,0});
    buffers[2] = crossing; sample(5,0.9,false,5);
    auto* unbounded = gpu.createBuffer(2|4,{(8u<<16),(8u<<16)|0xffffu|(192u<<24),0,0});
    buffers[2] = unbounded; sample(6,0.9,false,6);
    globals[0] = 2;
    globals[2] = 2;
    auto* twoSectionGlobals = gpu.createBuffer(2 | 4, globals);
    auto* twoSections = gpu.createBuffer(2 | 4, {0, 0, 0, 1, 0, 0, 0, 0, 0, 0,
        64, 16, 0, 1, 0, 0, 0, 0, 0, 0});
    const std::array<void*, 6> groupedBuffers{constants, sections, atlas, twoSectionGlobals, twoSections, unbounded};
    const std::array<uint64_t, 6> groupedOffsets{}, groupedLengths{256, 40, 16, 256, 80, 16};
    const std::array<uint32_t, 2> sectionCounts{1, 2}, capacities{1, 2};
    mcdr_dx12BeginRenderPass(gpu.context, nullptr, 0, nullptr, nullptr, nullptr, depth, 0, 1, 0.9, 0, 0, w, h);
    for (uint32_t group = 0; group < 2; ++group) {
        std::array<void*, 2> batches{};
        require(mcdr_dx12PrepareTerrainWorkGraphBatches(gpu.context, groupedProgram, groupedBuffers.data(),
            groupedOffsets.data(), groupedLengths.data(), 3, sectionCounts.data(), capacities.data(),
            static_cast<uint32_t>(batches.size()), 7, batches.data()) == 1, "Prepare grouped Hi-Z terrain");
        for (uint32_t page = 0; page < batches.size(); ++page) {
            require(mcdr_dx12CopyTerrainVisibilityCounts(gpu.context, batches[page], readback,
                (8 + group * batches.size() + page) * 8) == 1, "Copy grouped Hi-Z counts");
            mcdr_dx12DestroyTerrainBatch(batches[page]);
        }
        if (group == 0) mcdr_dx12ClearDepthTextureRegion(gpu.context, depth, 0.0, 35, 16, 1, 1);
    }
    mcdr_dx12EndRenderPass(gpu.context);
    gpu.submitAndWait();
    const auto counts=gpu.read(readback,24);
    require(counts==Words{0,0,1,0,1,0,1,0,1,0,1,0,1,0,0,0,0,0,2,0,0,0,2,0},
        "Hi-Z visibility counts, single-page and grouped with shared depth");
    mcdr_dx12AbortDisplayFrame(gpu.context);
    mcdr_dx12DestroyTerrainWorkGraph(program);
    mcdr_dx12DestroyTerrainWorkGraph(groupedProgram);
    std::cout << "PASS real D32 -> depth pyramid -> terrain WG/Finalize: occluded, hole, in front, equal, disabled, near clipping, unbounded, same-layer reuse\n";
    std::cout << "PASS grouped terrain ABI: two independent outputs and reusable Hi-Z snapshot\n";
}

enum class TimingSequence { SingleRecording, PairSubmission };

void timeGraphs(DeviceRun& gpu, const std::array<void*, 2>& programs, const fs::path& directory,
                TimingSequence sequence) {
    constexpr uint32_t samples = 16;
    const auto frequency = MCDR_D3D12_get_timestamp_frequency();
    require(frequency > 0, "Timestamp frequency");
    std::cout << "Timestamp frequency=" << frequency << " Hz; GPU duration includes graph dispatch and "
        "its UAV barrier, excludes initialize copy/readback; alternating old/new order; 1 warmup each.\n";
    std::vector<uint32_t> sparseDirections(64, 1u);
    std::vector<bool> sparseExpected(64, false);
    sparseDirections[63] = 2u;
    sparseExpected[63] = true;
    std::vector<Case> workloads{
        {"dense-16x4096", std::vector<Section>(16, {4096, 10, false, {2}, {true}}), 65536, 1},
        {"sparse-16x4096-one-per64", std::vector<Section>(16,
            {4096, 10, false, sparseDirections, sparseExpected}), 65536, 1},
        {"tails-1024x1", std::vector<Section>(1024, {1, 10, false, {2}, {true}}), 1024, 1}
    };
    if (sequence == TimingSequence::PairSubmission) workloads.pop_back();
    const auto sequenceName = sequence == TimingSequence::PairSubmission ? "pair-submission" : "single-recording";
    std::cout << "TIMING sequence=" << sequenceName << '\n';
    std::ofstream csv(directory / (sequence == TimingSequence::PairSubmission ? "timings-pairs.csv" : "timings.csv"));
    std::ofstream lifecycle(directory / (std::string(sequenceName) + "-lifecycle.csv"));
    lifecycle << "workload,round,recording_ordinal,first_version,old_query,new_query,completed_fence\n";
    csv << "workload,round,version,gpu_ticks,gpu_us\n";
    for (const auto& test : workloads) {
        const auto input = buildInput(test, 1);
        Words globals(64, 0u);
        globals[0] = test.capacity;
        globals[1] = test.cullEnabled;
        globals[2] = static_cast<uint32_t>(test.sections.size());
        Words initial(8 + test.sections.size() * 8 + test.capacity * 2 + 16, canary);
        std::fill(initial.begin(), initial.begin() + 8, 0u);
        initial[2] = static_cast<uint32_t>(test.sections.size());
        initial[3] = test.capacity;
        auto* constants = gpu.createBuffer(2 | 4, globals);
        auto* candidates = gpu.createBuffer(2 | 4, input.candidates);
        auto* atlas = gpu.createBuffer(2 | 4, input.atlas);
        auto* upload = gpu.createBuffer(2 | 4, initial);
        auto* output = gpu.createBuffer(1024 | 4 | 8, initial);
        const auto bytes = static_cast<uint64_t>(initial.size() * 4);
        const std::array<mcdr_object*, 4> bindings{constants, candidates, atlas, output};
        const std::array<uint64_t, 4> offsets{};
        const std::array<uint64_t, 4> lengths{globals.size() * 4, input.candidates.size() * 4,
            input.atlas.size() * 4, bytes};
        alignas(16) const std::array<uint32_t, 4> record{
            (static_cast<uint32_t>(test.sections.size()) + 63u) / 64u, 1u, 1u,
            static_cast<uint32_t>(test.sections.size())};
        auto* pool = mcdr_dx12CreateQueryPool(samples * 4);
        require(pool != nullptr, "Create timestamp query pool");
        gpu.queryPools.push_back(pool);
        for (const auto* program : programs) {
            gpu.begin();
            require(mcdr_dx12CopyBufferChecked(gpu.context, upload, 0, output, 0, bytes) == 1, "Warmup initialize");
            require(mcdr_dx12DispatchWorkGraph(gpu.context, const_cast<void*>(program), record.data(), 1, 16,
                bindings.data(), offsets.data(), lengths.data(), 4) == 1, "Warmup dispatch");
            gpu.submitAndWait();
        }
        if (sequence == TimingSequence::SingleRecording) gpu.begin();
        for (uint32_t round = 0; round < samples; ++round) {
            if (sequence == TimingSequence::PairSubmission) gpu.begin();
            for (uint32_t position = 0; position < 2; ++position) {
                const auto version = (round + position) % 2;
                const auto query = static_cast<int32_t>((round * 2 + version) * 2);
                require(mcdr_dx12CopyBufferChecked(gpu.context, upload, 0, output, 0, bytes) == 1, "Timed initialize");
                mcdr_dx12WriteTimestamp(gpu.context, pool, query);
                require(mcdr_dx12DispatchWorkGraph(gpu.context, programs[version], record.data(), 1, 16,
                    bindings.data(), offsets.data(), lengths.data(), 4) == 1, "Timed dispatch");
                mcdr_dx12WriteTimestamp(gpu.context, pool, query + 1);
            }
            if (sequence == TimingSequence::PairSubmission) {
                gpu.submitAndWait();
                lifecycle << test.name << ',' << round << ',' << gpu.recordingOrdinal << ','
                    << (round % 2 == 0 ? "old" : "new") << ',' << round * 4 << ',' << round * 4 + 2
                    << ',' << gpu.completedFence << '\n';
            }
        }
        if (sequence == TimingSequence::SingleRecording) gpu.submitAndWait();
        std::array<int64_t, samples * 4> timestamps{};
        require(mcdr_dx12ReadQueryValues(pool, 0, static_cast<int32_t>(timestamps.size()), timestamps.data()) == 1,
            "Read timestamp values");
        std::array<std::vector<double>, 2> durations;
        for (uint32_t round = 0; round < samples; ++round) {
            for (uint32_t version = 0; version < 2; ++version) {
                const auto query = (round * 2 + version) * 2;
                const auto ticks = timestamps[query + 1] - timestamps[query];
                require(ticks > 0, "Positive GPU time");
                const auto microseconds = static_cast<double>(ticks) * 1e6 / static_cast<double>(frequency);
                durations[version].push_back(microseconds);
                csv << test.name << ',' << round << ',' << (version == 0 ? "old" : "new") << ','
                    << ticks << ',' << std::fixed << std::setprecision(6) << microseconds << '\n';
            }
        }
        std::array<double, 2> medians{};
        for (size_t version = 0; version < 2; ++version) {
            std::sort(durations[version].begin(), durations[version].end());
            medians[version] = (durations[version][samples / 2 - 1] + durations[version][samples / 2]) * .5;
            std::cout << "TIMING " << test.name << ' ' << (version == 0 ? "old" : "new")
                << " median_us=" << medians[version] << " min_us=" << durations[version].front()
                << " max_us=" << durations[version].back()
                << " mean_us=" << std::accumulate(durations[version].begin(), durations[version].end(), 0.0) / samples
                << " samples=" << samples << '\n';
        }
        std::cout << "TIMING " << test.name << " new/old=" << medians[1] / medians[0] << '\n';
    }
}

void measureWaveWidth(DeviceRun& gpu, const fs::path& directory) {
    const std::string source = R"(
RWByteAddressBuffer result : register(u0);
struct Record { uint unused; };
[Shader("node")][NodeLaunch("broadcasting")][NodeIsProgramEntry]
[NodeDispatchGrid(1,1,1)][NumThreads(64,1,1)]
void Entry(DispatchNodeInputRecord<Record> input, uint thread : SV_GroupIndex) {
    result.Store(thread * 4u, WaveGetLaneCount());
})";
    const auto dxil = compile(source, "", "lib_6_9", directory / "wave-width.dxil");
    auto* program = gpu.createProgram(dxil, "WaveWidth", "Entry", 4, {2, 0, 0});
    const Words empty(64, 0);
    auto* output = gpu.createBuffer(1024 | 4 | 8, empty);
    auto* readback = gpu.createBuffer(1 | 8, empty);
    const std::array<mcdr_object*, 1> bindings{output};
    const std::array<uint64_t, 1> offsets{0}, lengths{256};
    const uint32_t record = 0;
    gpu.begin();
    require(mcdr_dx12DispatchWorkGraph(gpu.context, program, &record, 1, 4,
        bindings.data(), offsets.data(), lengths.data(), 1) == 1, "Measure wave width");
    require(mcdr_dx12CopyBufferChecked(gpu.context, output, 0, readback, 0, 256) == 1, "Copy wave width");
    gpu.submitAndWait();
    const auto widths = gpu.read(readback, 64);
    const std::set<uint32_t> unique(widths.begin(), widths.end());
    std::cout << "Actual runtime wave lane counts:";
    for (const auto width : unique) std::cout << ' ' << width;
    std::cout << '\n';
}
}

int main(int argumentCount, char** arguments) {
    try {
        require(argumentCount == 5 || argumentCount == 6,
            "Usage: terrain-nodes.exe new.hlsl old.hlsl arguments.hlsl report-directory [--pairs-only]");
        const bool pairsOnly = argumentCount == 6 && std::string(arguments[5]) == "--pairs-only";
        require(argumentCount == 5 || pairsOnly, "Unknown mode");
        std::array<char, 16384> description{};
        require(mcdr_dx12CreateDevice(description.data(), static_cast<int32_t>(description.size())) > 0,
            "Create device");
        std::cout << description.data() << '\n';
        require(mcdr_dx12GetAdapterInfo(description.data(), static_cast<int32_t>(description.size())) > 0,
            "Query adapter");
        std::cout << description.data() << '\n';
        {
            DeviceRun gpu;
            const fs::path directory(arguments[4]);
            if (!pairsOnly) measureWaveWidth(gpu, directory);
            const std::array<std::string, 2> versions{"old", "new"};
            const std::array<std::string, 2> sources{readText(arguments[2]), readText(arguments[1])};
            const Section mixed{129, 10, false, {1, 2, 64, 128, 0}, {false, true, true, true, false}};
            std::vector<Case> cases;
            for (const auto count : {0u, 1u, 63u, 64u, 65u, 129u}) {
                cases.push_back({"visible-tail-" + std::to_string(count),
                    {{count, 10, false, {2}, {true}}}, std::max(count, 1u), 1});
                cases.push_back({"culled-tail-" + std::to_string(count),
                    {{count, 10, false, {1}, {false}}}, std::max(count, 1u), 1});
            }
            cases.push_back({"mixed-directions", {mixed}, 129, 1});
            cases.push_back({"runtime-cull-disabled", {mixed}, 129, 0});
            cases.push_back({"far-meshlet-bounds", {{65, 10000, false, {2, 64, 128}, {false, false, true}}}, 65, 1});
            cases.push_back({"far-section-bounds", {{65, 10000, true, {128}, {false}}}, 65, 1});
            cases.push_back({"multi-section", {{0, 0, false, {2}, {true}}, mixed,
                {63, 10, false, {2}, {true}}, {65, 10, false, {1}, {false}},
                {1, 10000, false, {128}, {true}}}, 400, 1});
            std::vector<Section> sectionTail(65, {1, 10, false, {2}, {true}});
            sectionTail[63] = {1, 10000, true, {128}, {false}};
            cases.push_back({"section-entry-tail-65", sectionTail, 65, 1});
            cases.push_back({"capacity-exact", {{65, 10, false, {2}, {true}},
                {64, 10, false, {2}, {true}}}, 129, 1});
            cases.push_back({"capacity-overflow", {{65, 10, false, {2}, {true}},
                {64, 10, false, {2}, {true}}}, 64, 1});
            cases.push_back({"capacity-one", {mixed}, 1, 1});
            std::array<std::vector<std::set<Work>>, 2> results;
            std::array<void*, 2> timedPrograms{};
            for (uint32_t backface = pairsOnly ? 1u : 0u; backface <= 1; ++backface) {
                for (size_t version = 0; version < versions.size(); ++version) {
                    const auto source = shaderPrefix(backface) + sources[version];
                    const auto stem = versions[version] + "-backface-" + std::to_string(backface);
                    std::ofstream(directory / (stem + ".hlsl"), std::ios::binary) << source;
                    const auto dxil = compile(source, "", "lib_6_9", directory / (stem + ".dxil"));
                    auto* program = gpu.createProgram(dxil, "Terrain", "SectionEntry", 16,
                        {0, 8, 0, 1, 15, 0, 1, 16, 0, 2, 0, 0});
                    if (!pairsOnly && version == 1) {
                        dispatchCase(gpu, program, {"outside-right-plane", {{1, 41, true, {2}, {false}}}, 1, 1}, backface, versions[version]);
                        dispatchCase(gpu, program, {"intersects-right-plane", {{1, 39, true, {2}, {true}}}, 1, 1}, backface, versions[version]);
                    }
                    if (backface == 1) timedPrograms[version] = program;
                    results[version].clear();
                    if (!pairsOnly) {
                        for (const auto& test : cases)
                            results[version].push_back(dispatchCase(gpu, program, test, backface, versions[version]));
                    }
                }
                if (pairsOnly) continue;
                for (size_t index = 0; index < cases.size(); ++index) {
                    const auto expected = buildInput(cases[index], backface).expected.size();
                    if (expected <= cases[index].capacity)
                        require(results[0][index] == results[1][index], "Old/new set " + cases[index].name);
                }
            }
            if (!pairsOnly) {
                // Rotate world X into view Y. Offset clip Y to put the upper plane at relative X=24.
                const std::string camera =
                    "#define TERRAIN_CAMERA_BLOCK int3(30000000,0,0)\n"
                    "#define TERRAIN_CAMERA_OFFSET float3(0,0,0)\n"
                    "#define TERRAIN_MODEL_VIEW float4x4(0,1,0,0,-1,0,0,0,0,0,1,0,0,0,0,1)\n"
                    "#define TERRAIN_PROJECTION float4x4(.03125,0,0,0,0,.03125,0,0,0,0,1,0,0,.25,0,1)\n"
                    "#define TERRAIN_BACKFACE_CULL 0\n";
                const auto dxil = compile(camera + sources[1], "", "lib_6_9", directory / "rotated.dxil");
                auto* program = gpu.createProgram(dxil, "Terrain", "SectionEntry", 16,
                    {0, 8, 0, 1, 15, 0, 1, 16, 0, 2, 0, 0});
                for (const bool sectionBounds : {true, false}) {
                    dispatchCase(gpu, program, {"rotated-offset-far-camera",
                        {{1, 30000024, sectionBounds, {64}, {true}},
                         {1, 30000025, sectionBounds, {64}, {false}}}, 2, 1}, 0, "new");
                }
            }
            if (!pairsOnly) for (const auto width : {32u, 64u}) {
                auto source = shaderPrefix(1) + sources[1];
                const auto target = source.find("void MeshletRange(");
                require(target != std::string::npos, "Find MeshletRange for offline WaveSize attribute");
                source.insert(target, "[WaveSize(" + std::to_string(width) + ")]\n");
                const auto stem = "new-offline-wave" + std::to_string(width);
                std::ofstream(directory / (stem + ".hlsl"), std::ios::binary) << source;
                compile(source, "", "lib_6_9", directory / (stem + ".dxil"));
                std::cout << "PASS offline WaveSize(" << width << ") compile; not dispatched.\n";
            }
            if (!pairsOnly) {
                const auto argumentSource = readText(arguments[3]);
                compile(argumentSource, "InitializeTerrain", "cs_6_9", directory / "initialize.dxil");
                compile(argumentSource, "FinalizeTerrainArguments", "cs_6_9", directory / "finalize.dxil");
                std::cout << "PASS production argument compute entries compile. "
                    "Hi-Z test below dispatches them via the terrain ABI.\n";
                std::cout << "PASS " << cases.size() * 4 << " production graph dispatches; old/new complete sets equal; "
                    "overflow subsets individually valid, unique and bounded.\n";
            }
            if (!pairsOnly) {
                checkTerrainPageRelocation();
                checkGroupedPages(gpu, sources[1], directory);
                checkPageTable(sources[1], arguments[3], directory);
                checkDepthPyramid(gpu, arguments[1], arguments[3], directory);
            }
            timeGraphs(gpu, timedPrograms, directory,
                pairsOnly ? TimingSequence::PairSubmission : TimingSequence::SingleRecording);
        }
        require(mcdr_dx12DestroyDeviceChecked() == 1, "Destroy device");
        return 0;
    } catch (const std::exception& failure) {
        std::cerr << failure.what() << '\n';
        std::cerr << "Abort cleanup: process exit retains resources if a submitted fence was not completed.\n";
        return 1;
    }
}
