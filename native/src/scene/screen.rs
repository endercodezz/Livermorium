//! Ray programs over the finished scene.
use super::*;

impl Scene {
    pub(super) unsafe fn set(&self, frame: usize, i: usize) -> Result<vk::DescriptorSet> {
        let layouts = [self.layouts[i]];
        unsafe {
            Ok(api(self.dev.allocate_descriptor_sets(
                &vk::DescriptorSetAllocateInfo::default()
                    .descriptor_pool(self.frames[frame].pool)
                    .set_layouts(&layouts),
            ))?[0])
        }
    }

    /// Record screen programs that trace the scene of a recorded frame.
    /// The head holds the command buffer, then samplers for nearest, smooth and repeating reads.
    /// # Safety
    /// Render thread, outside render passes, before [retire] for this frame. Views live as long as the submission.
    pub unsafe fn screen(
        &self,
        frame: usize,
        head: &[i64; PASS_HEAD],
        passes: &[[i64; PASS]],
    ) -> Result<()> {
        use vk::DescriptorType as T;
        let f = self
            .frames
            .get(frame)
            .filter(|f| f.busy)
            .ok_or("Unknown ray frame")?;
        let cmd = vk::CommandBuffer::from_raw(head[0] as u64);
        let part = |offset: u64, range: u64| {
            [vk::DescriptorBufferInfo::default()
                .buffer(f.host.handle)
                .offset(offset)
                .range(range)]
        };
        let uniform = part(0, FRAME as u64);
        let lights = part(512, (HEAD - 512) as u64);
        let sections = part(HEAD as u64 + u64::from(f.capacity) * 64, vk::WHOLE_SIZE);
        let tops = [f.top];
        let point = vk::PipelineBindPoint::COMPUTE;
        for pass in passes {
            let pipeline = *usize::try_from(pass[0])
                .ok()
                .and_then(|i| self.screens.get(i))
                .ok_or("Unknown ray program")?;
            let images: Vec<_> = pass[4..]
                .iter()
                .enumerate()
                .map(|(i, view)| {
                    // The last two sampled views are the sky and the noise.
                    let sampler = match i {
                        9 => head[2],
                        10 => head[3],
                        _ => head[1],
                    };
                    [vk::DescriptorImageInfo::default()
                        .image_view(vk::ImageView::from_raw(*view as u64))
                        .sampler(vk::Sampler::from_raw(sampler as u64))
                        .image_layout(vk::ImageLayout::GENERAL)]
                })
                .collect();
            // Every slot needs a valid image. The atlas fills the rest.
            let skins: Vec<_> = (0..SKINS)
                .map(|i| match f.skins.get(i) {
                    Some(view) => vk::DescriptorImageInfo {
                        image_view: *view,
                        ..images[2][0]
                    },
                    None => images[2][0],
                })
                .collect();
            unsafe {
                let set = self.set(frame, SCREEN)?;
                let write = |slot: u32, ty: T| {
                    vk::WriteDescriptorSet::default()
                        .dst_set(set)
                        .dst_binding(slot)
                        .descriptor_type(ty)
                };
                let mut scene = vk::WriteDescriptorSetAccelerationStructureKHR::default()
                    .acceleration_structures(&tops);
                let mut writes = vec![
                    write(0, T::UNIFORM_BUFFER).buffer_info(&uniform),
                    write(1, T::ACCELERATION_STRUCTURE_KHR)
                        .descriptor_count(1)
                        .push_next(&mut scene),
                    write(2, T::STORAGE_BUFFER).buffer_info(&sections),
                    write(3, T::STORAGE_BUFFER).buffer_info(&lights),
                ];
                for (i, image) in images.iter().enumerate() {
                    let ty = if i < SAMPLED {
                        T::COMBINED_IMAGE_SAMPLER
                    } else {
                        T::STORAGE_IMAGE
                    };
                    writes.push(write(4 + i as u32, ty).image_info(image));
                }
                writes.push(write(SKIN_SLOT, T::COMBINED_IMAGE_SAMPLER).image_info(&skins));
                self.dev.update_descriptor_sets(&writes, &[]);
                self.dev.cmd_bind_pipeline(cmd, point, pipeline);
                let layout = self.pipeline_layouts[SCREEN];
                self.dev
                    .cmd_bind_descriptor_sets(cmd, point, layout, 0, &[set], &[]);
                let push = (pass[1] as i32).to_ne_bytes();
                self.dev
                    .cmd_push_constants(cmd, layout, vk::ShaderStageFlags::COMPUTE, 0, &push);
                let groups = |size: i64| (size.clamp(1, 16384) as u32).div_ceil(8);
                self.dev
                    .cmd_dispatch(cmd, groups(pass[2]), groups(pass[3]), 1);
                self.barrier(cmd);
            }
        }
        Ok(())
    }
}
