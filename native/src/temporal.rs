//! Backend-independent inputs for a future temporal pass.
//! A validated description is not authorization to access the images.
use ash::vk;

#[derive(Clone, Copy, PartialEq, Eq)]
pub struct Extent(pub u32, pub u32);

#[derive(Clone, Copy)]
pub struct Image {
    pub handle: vk::Image,
    pub size: Extent,
    pub generation: u64,
}

pub struct Inputs {
    pub color: Image,
    pub depth: Image,
    /// Current-to-previous displacement in render pixels, excluding jitter.
    pub motion: Image,
    pub output: Image,
    pub jitter_pixels: [f32; 2],
    pub previous: Option<Image>,
    pub camera_cut: bool,
}

#[derive(PartialEq, Eq, Debug)]
pub enum History {
    Reset,
    Reuse,
}

impl Inputs {
    pub fn validate(&self) -> Result<History, &'static str> {
        let render = self.color.size;
        let display = self.output.size;
        if render.0 == 0
            || render.1 == 0
            || render.0 > display.0
            || render.1 > display.1
            || self.depth.size != render
            || self.motion.size != render
        {
            return Err("Incompatible image extents");
        }
        if !self.jitter_pixels.iter().all(|v| v.is_finite()) {
            return Err("Invalid jitter");
        }
        let images = [self.color, self.depth, self.motion, self.output];
        for (index, img) in images.iter().enumerate() {
            if img.generation != self.color.generation
                || img.handle == vk::Image::null()
                || images[..index]
                    .iter()
                    .any(|other| other.handle == img.handle)
            {
                return Err("Missing, stale or aliased image");
            }
        }
        if let Some(prev) = self.previous
            && !self.camera_cut
            && prev.size == display
            && prev.generation == self.color.generation
            && prev.handle != vk::Image::null()
            && !images.iter().any(|v| v.handle == prev.handle)
        {
            return Ok(History::Reuse);
        }
        Ok(History::Reset)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use ash::vk::Handle;
    #[test]
    fn temporal_contract() {
        let image = |id| Image {
            handle: vk::Image::from_raw(id),
            size: Extent(800, 600),
            generation: 1,
        };
        let mut frame = Inputs {
            color: image(1),
            depth: image(2),
            motion: image(3),
            output: image(4),
            previous: Some(image(5)),
            jitter_pixels: [0.25, -0.25],
            camera_cut: false,
        };
        assert_eq!(frame.validate(), Ok(History::Reuse));
        frame.camera_cut = true;
        assert_eq!(frame.validate(), Ok(History::Reset));
        frame.camera_cut = false;
        frame.output.size = Extent(1600, 1200);
        assert_eq!(frame.validate(), Ok(History::Reset));
        frame.motion = frame.depth;
        assert!(frame.validate().is_err());
    }
}
