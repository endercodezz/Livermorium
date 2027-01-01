//! What the game hands to an upscaler that remembers earlier frames: DLSS and FSR 3.1.
use ash::vk::{self, Handle};

/// The render size and the output size from their four sides.
pub fn sizes(sides: [i64; 4]) -> Result<[[u32; 2]; 2], String> {
    if sides.iter().any(|v| !(32..=16384).contains(v)) {
        return Err("Invalid image size".into());
    }
    let [rw, rh, ow, oh] = sides.map(|v| v as u32);
    if rw > ow || rh > oh {
        return Err("The world is larger than the screen".into());
    }
    Ok([[rw, rh], [ow, oh]])
}

#[derive(Clone, Copy)]
pub struct Picture {
    pub view: vk::ImageView,
    pub image: vk::Image,
    pub format: vk::Format,
}

pub struct Frame {
    /// Color, depth, motion from this frame to the last one in render pixels, then the output.
    pub images: [Picture; 4],
    /// How far the image was moved, in render pixels along the columns and rows of the images.
    pub jitter: [f32; 2],
    pub milliseconds: f32,
    pub reset: bool,
}

impl Frame {
    pub fn read(images: [i64; 12], values: [f32; 4]) -> Result<Self, String> {
        if !values.iter().all(|v| v.is_finite()) || values[..2].iter().any(|v| v.abs() > 0.5) {
            return Err("Invalid jitter".into());
        }
        let picture = |at: usize| Picture {
            view: vk::ImageView::from_raw(images[at * 3] as u64),
            image: vk::Image::from_raw(images[at * 3 + 1] as u64),
            format: vk::Format::from_raw(images[at * 3 + 2] as i32),
        };
        let images = [0, 1, 2, 3].map(picture);
        for (at, one) in images.iter().enumerate() {
            if one.view.is_null()
                || one.image.is_null()
                || images[..at].iter().any(|other| other.image == one.image)
            {
                return Err("Missing or repeated image".into());
            }
        }
        Ok(Self {
            images,
            jitter: [values[0], values[1]],
            milliseconds: values[2],
            reset: values[3] != 0.0,
        })
    }

    /// Orders earlier work before the upscaler and makes the inputs readable. The output stays in the general layout.
    ///
    /// # Safety
    /// `commands` is recording on `device` outside a render pass, and every image is in the general layout.
    pub unsafe fn lend(&self, device: &ash::Device, commands: vk::CommandBuffer) {
        let (from, to) = (
            vk::ImageLayout::GENERAL,
            vk::ImageLayout::SHADER_READ_ONLY_OPTIMAL,
        );
        unsafe { self.transition(device, commands, from, to) };
    }

    /// Undoes [`Frame::lend`] and orders the upscaler before later work.
    ///
    /// # Safety
    /// As [`Frame::lend`], which has to come first in the same command buffer.
    pub unsafe fn take_back(&self, device: &ash::Device, commands: vk::CommandBuffer) {
        let (from, to) = (
            vk::ImageLayout::SHADER_READ_ONLY_OPTIMAL,
            vk::ImageLayout::GENERAL,
        );
        unsafe { self.transition(device, commands, from, to) };
    }

    unsafe fn transition(
        &self,
        device: &ash::Device,
        commands: vk::CommandBuffer,
        from: vk::ImageLayout,
        to: vk::ImageLayout,
    ) {
        let (write, all) = (
            vk::AccessFlags::MEMORY_WRITE,
            vk::AccessFlags::MEMORY_READ | vk::AccessFlags::MEMORY_WRITE,
        );
        let barriers = [0, 1, 2].map(|i| {
            vk::ImageMemoryBarrier::default()
                .old_layout(from)
                .new_layout(to)
                .src_access_mask(write)
                .dst_access_mask(all)
                .src_queue_family_index(vk::QUEUE_FAMILY_IGNORED)
                .dst_queue_family_index(vk::QUEUE_FAMILY_IGNORED)
                .image(self.images[i].image)
                .subresource_range(range(self.images[i].format))
        });
        // The output keeps its layout, so a plain barrier orders it.
        let memory = vk::MemoryBarrier::default()
            .src_access_mask(write)
            .dst_access_mask(all);
        unsafe {
            device.cmd_pipeline_barrier(
                commands,
                vk::PipelineStageFlags::ALL_COMMANDS,
                vk::PipelineStageFlags::ALL_COMMANDS,
                vk::DependencyFlags::empty(),
                &[memory],
                &[],
                &barriers,
            );
        }
    }
}

pub fn range(format: vk::Format) -> vk::ImageSubresourceRange {
    vk::ImageSubresourceRange {
        aspect_mask: if format == vk::Format::D32_SFLOAT {
            vk::ImageAspectFlags::DEPTH
        } else {
            vk::ImageAspectFlags::COLOR
        },
        base_mip_level: 0,
        level_count: 1,
        base_array_layer: 0,
        layer_count: 1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sizes_are_checked() {
        assert_eq!(
            sizes([1280, 720, 1920, 1080]),
            Ok([[1280, 720], [1920, 1080]])
        );
        for sides in [
            [1280, 720, 640, 360],
            [8, 8, 640, 360],
            [-1, 360, 640, 360],
            [640, 360, 640, 99999],
        ] {
            assert!(sizes(sides).is_err());
        }
    }

    #[test]
    fn frames_are_checked() {
        let images = std::array::from_fn(|i| i as i64 + 1);
        assert!(Frame::read(images, [0.25, -0.5, 8.0, 1.0]).unwrap().reset);
        assert!(Frame::read(images, [0.75, 0.0, 8.0, 0.0]).is_err());
        assert!(Frame::read(images, [f32::NAN, 0.0, 8.0, 0.0]).is_err());
        let mut repeated = images;
        repeated[10] = repeated[1];
        assert!(Frame::read(repeated, [0.0; 4]).is_err());
        assert!(Frame::read([0; 12], [0.0; 4]).is_err());
    }
}
