# FSR and XeSS

Notes for the next upscalers, checked on 1 January 2027 against the SDK files, licenses and issue trackers. The mod can [upscale with FSR 3.1](architecture.md#amd-fsr-31) when a player names the library, and [the checks](validation.md#amd-fsr-31) compare it with DLSS. Nothing else here has been built or measured. For the NVIDIA side, see [how DLSS works here](architecture.md#nvidia-dlss).

**Decision:** integrate AMD FSR SDK 2.4.0 first. One Vulkan library covers AMD, Intel and NVIDIA cards, and its license allows bundling. XeSS comes second, mainly for Intel Arc.

## FSR versions

AMD uses one name for different techniques.

| Version | How it works | What it needs |
| --- | --- | --- |
| FSR 1 | Enlarges and sharpens a single frame | The image only |
| FSR 2 | Collects detail from earlier frames | Also depth, motion vectors and camera jitter |
| FSR 3.1 | Improves on FSR 2. Frame generation is separate and optional | Same as FSR 2 |
| FSR 4 | Collects earlier frames with a neural network | Same, plus a supported Radeon GPU |

The mod ships [FSR 1](architecture.md#fsr-1) because it came before motion vectors and camera jitter. Both exist now for TAA and DLSS, so FSR 3.1 comes next. It replaces FSR 2, and the same library still contains FSR 2.3.4 in case 3.1 misbehaves somewhere. FSR 1 stays as a simple fallback that needs no library, runs on Linux and keeps no history that could leave trails.

## Comparison

| | [FSR SDK 2.4.0](https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK/tree/v2.4.0) | [XeSS SDK 3.0.2](https://github.com/intel/xess/tree/v3.0.2) |
| --- | --- | --- |
| License | The [license file](https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK/blob/v2.4.0/Kits/FidelityFX/docs/license.md) lists the Vulkan DLLs under its MIT terms | [Intel Simplified Software License](https://github.com/intel/xess/blob/v3.0.2/LICENSE.txt): unmodified binaries only, no reverse engineering |
| Bundling | Allowed with the notice | Allowed with the license and the third-party list |
| Upscaler DLL | About 36 MB plus a small loader | About 78 MB. The DLSS library has 59 MB |
| GPUs on Vulkan | FSR 4 on supported Radeon cards, FSR 3.1.6 on others | Intel Iris Xe and newer, and other cards with the required features |
| Scale of Quality, Balanced, Performance | 1.5, 1.7, 2.0, as in our DLSS modes | 1.7, 2.0, 2.3, or 1.5, 1.7, 2.0 in legacy mode |
| Frame generation on Vulkan | Yes | No, Direct3D 12 only |
| Linux | No prebuilt library. Sources of the Vulkan backend and FSR 3 are public | No library |
| Other requirements | 16-bit UNORM storage and typed storage reads for FSR 3 | Visual C++ runtime, `VK_EXT_mutable_descriptor_type` and storage writes without a format |

Both read the color, depth, motion and camera offset that DLSS already gets. AMD's official Vulkan support had stopped with SDK 1.1.4 and returned in 2.4.0.

## Known risks

- FSR 4 can be slow on older Radeon cards. One project measured about 5.5 ms at 2560×1440 on an RX 6800 XT, where FSR 3 was faster ([issue 222](https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK/issues/222)). Prefer FSR 3.1 on the RX 6000 series until that is measured.
- AMD's release notes include the RX 6000 series in FSR 4 support, while the limitations in its FSR 4 guide start at the RX 7000 series. Ask the library which versions it offers instead of keeping a list of cards.
- Others report validation warnings from FSR 3.1.6 about storage image formats ([issue 220](https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK/issues/220)). They did not appear here.
- The API guide does not list the Vulkan features FSR 4 needs. AMD's sample enables cooperative matrices, 8-bit floats and integer dot products when available. The game creates the device, so these must be requested before that, as for DLSS.
- AMD's library asks the card what it supports, never what the device has enabled. FSR 3.1.6 also needs `VK_KHR_compute_shader_derivatives` and 16-bit integers, which AMD's guide does not mention. NVIDIA's driver accepts the programs without them, so only the validation layer shows this.
- The development PC has an RTX 5060 Ti. It can test FSR 3.1 and the cross-vendor version of XeSS, but neither FSR 4 nor the version of XeSS for Intel GPUs.

## Plan

1. Bring AMD's library and its license notice with the mod and offer FSR 3.1 in the menu. Upscaling itself works.
2. Offer FSR 4 as experimental until someone tests it on a Radeon card.
3. Add XeSS once someone can test it on Intel Arc.
4. Build FSR 3.1 from source for Linux.

AMD [recommends](https://gpuopen.com/amd-fsr-naming-guidelines/) a single menu entry without version numbers, so the menu would offer **AMD FSR**, which picks 3.1 or 4, next to **FSR 1**.
