use ash::vk::{self, Handle};
use std::{mem::transmute, ptr};

// Addresses come from the same live LWJGL device. Never store dispatch pointers
// or handles beyond the synchronous call on the client thread.
pub unsafe fn probe(args: [i64; 5], bytes: &[u8]) -> Result<String, String> {
    let [device, physical, heaps, create, destroy] = args;
    if args.contains(&0) || !bytes.len().is_multiple_of(4) || bytes.len() > 1048576 {
        return Err("Invalid Vulkan arguments".into());
    }
    let words: Vec<_> = bytes
        .as_chunks::<4>()
        .0
        .iter()
        .map(|b| u32::from_le_bytes(*b))
        .collect();
    if words.len() < 5 || words[0] != 0x07230203 {
        return Err("Invalid SPIR-V header".into());
    }
    let dev = vk::Device::from_raw(device as u64);
    let get_memory: vk::PFN_vkGetPhysicalDeviceMemoryProperties =
        unsafe { transmute(heaps as usize) };
    let make: vk::PFN_vkCreateShaderModule = unsafe { transmute(create as usize) };
    let free: vk::PFN_vkDestroyShaderModule = unsafe { transmute(destroy as usize) };
    let mut memory = vk::PhysicalDeviceMemoryProperties::default();
    unsafe { get_memory(vk::PhysicalDevice::from_raw(physical as u64), &mut memory) };
    let local: u64 = memory.memory_heaps[..memory.memory_heap_count as usize]
        .iter()
        .filter(|h| h.flags.contains(vk::MemoryHeapFlags::DEVICE_LOCAL))
        .map(|h| h.size >> 20)
        .sum();
    let info = vk::ShaderModuleCreateInfo::default().code(&words);
    let mut module = vk::ShaderModule::null();
    let result = unsafe { make(dev, &info, ptr::null(), &mut module) };
    if result != vk::Result::SUCCESS {
        return Err(format!("vkCreateShaderModule returned {}", result.as_raw()));
    }
    // No submissions reference this module, so no queue idle or fence is needed.
    unsafe { free(dev, module, ptr::null()) };
    Ok(format!("Module OK | device-local heaps {local} MiB"))
}
