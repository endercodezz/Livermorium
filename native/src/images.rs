//! Images a pack declares in shaders.properties: its own storage images and raw 3D textures.
//! Programs refer to them by name. Sizes, formats and bindings come from here, never from the shader.
use crate::preprocess::identifier;
use crate::shaderpack::{Sources, clip};
use std::collections::BTreeMap;

type Result<T> = std::result::Result<T, String>;

/// First binding for storage images a pack declares itself. Eight fit before the storage buffers.
pub const BINDING: u32 = 40;
pub const MAX_BOUND: usize = 8;
const MAX_IMAGES: usize = 16;
const MAX_TEXTURES: usize = 16;
/// All custom images of one plan together.
const MAX_BYTES: u64 = 512 << 20;

/// GLSL name, client format and bytes per texel.
const FORMATS: [(&str, &str, u64); 30] = [
    ("r8", "R8_UNORM", 1),
    ("rg8", "RG8_UNORM", 2),
    ("rgba8", "RGBA8_UNORM", 4),
    ("r16", "R16_UNORM", 2),
    ("rg16", "RG16_UNORM", 4),
    ("rgba16", "RGBA16_UNORM", 8),
    ("r16f", "R16_FLOAT", 2),
    ("rg16f", "RG16_FLOAT", 4),
    ("rgba16f", "RGBA16_FLOAT", 8),
    ("r32f", "R32_FLOAT", 4),
    ("rg32f", "RG32_FLOAT", 8),
    ("rgba32f", "RGBA32_FLOAT", 16),
    ("r8ui", "R8_UINT", 1),
    ("rg8ui", "RG8_UINT", 2),
    ("rgba8ui", "RGBA8_UINT", 4),
    ("r16ui", "R16_UINT", 2),
    ("rg16ui", "RG16_UINT", 4),
    ("rgba16ui", "RGBA16_UINT", 8),
    ("r32ui", "R32_UINT", 4),
    ("rg32ui", "RG32_UINT", 8),
    ("rgba32ui", "RGBA32_UINT", 16),
    ("r8i", "R8_SINT", 1),
    ("rg8i", "RG8_SINT", 2),
    ("rgba8i", "RGBA8_SINT", 4),
    ("r16i", "R16_SINT", 2),
    ("rg16i", "RG16_SINT", 4),
    ("rgba16i", "RGBA16_SINT", 8),
    ("r32i", "R32_SINT", 4),
    ("rg32i", "RG32_SINT", 8),
    ("rgba32i", "RGBA32_SINT", 16),
];

/// True for a layout qualifier such as "rgba16f".
pub fn is_format(word: &str) -> bool {
    FORMATS.iter().any(|(name, ..)| *name == word)
}

/// What a sampler or image type reads: float "", signed "i" or unsigned "u", and whether it is 3D.
type Shape<'a> = (&'a str, bool);

fn shape<'a>(ty: &'a str, base: &str) -> Option<Shape<'a>> {
    let (scalar, dimensions) = ty.split_once(base)?;
    let volume = match dimensions {
        "2D" => false,
        "3D" => true,
        _ => return None,
    };
    matches!(scalar, "" | "i" | "u").then_some((scalar, volume))
}

pub fn sampler_type(ty: &str) -> Option<Shape<'_>> {
    shape(ty, "sampler")
}

pub fn image_type(ty: &str) -> Option<Shape<'_>> {
    shape(ty, "image")
}

/// One "image.<name>" entry.
#[derive(Clone, Debug, PartialEq)]
pub struct Image {
    pub name: String,
    pub sampler: String,
    /// Depth is zero for a 2D image.
    pub size: [u32; 3],
    pub format: &'static str,
    pub clear: bool,
    qualifier: &'static str,
    texel: u64,
}

impl Image {
    fn parse(name: &str, spec: &str) -> Result<Self> {
        let words: Vec<_> = spec.split_whitespace().collect();
        let [sampler, channels, internal, _, clear, relative, sizes @ ..] = words.as_slice() else {
            return Err("expected sampler, formats, type, clear, relative and size".into());
        };
        if !identifier(name) || !identifier(sampler) || name == *sampler {
            return Err("invalid name".into());
        }
        let (qualifier, format, texel) = *FORMATS
            .iter()
            .find(|(glsl, ..)| glsl.eq_ignore_ascii_case(internal))
            .ok_or_else(|| format!("unsupported format {}", clip(internal)))?;
        let integer = format.ends_with("INT");
        if channels.to_ascii_lowercase().ends_with("_integer") != integer {
            return Err("pixel format and internal format disagree".into());
        }
        let clear = flag(clear)?;
        if flag(relative)? {
            return Err("sizes relative to the screen are unsupported".into());
        }
        let size = match sizes {
            [x, y] => [dimension(x)?, dimension(y)?, 0],
            [x, y, z] => [dimension(x)?, dimension(y)?, dimension(z)?],
            _ => return Err("expected two or three dimensions".into()),
        };
        // The client checks volumes against the device limit before allocation.
        let limit = if size[2] == 0 { 4096 } else { 512 };
        if size.iter().any(|n| *n > limit) {
            return Err(format!("larger than {limit} texels on one side"));
        }
        Ok(Self {
            name: name.into(),
            sampler: (*sampler).into(),
            size,
            format,
            clear,
            qualifier,
            texel,
        })
    }

    fn scalar(&self) -> &'static str {
        match self.format {
            f if f.ends_with("UINT") => "u",
            f if f.ends_with("SINT") => "i",
            _ => "",
        }
    }

    pub fn bytes(&self) -> u64 {
        let [x, y, z] = self.size.map(u64::from);
        x * y * z.max(1) * self.texel
    }

    /// Name the client looks up for both the storage image and its sampler.
    pub fn resource(&self) -> String {
        format!("image.{}", self.name)
    }

    fn check(&self, ty: Option<Shape>) -> Result<()> {
        if ty != Some((self.scalar(), self.size[2] != 0)) {
            return Err(format!(
                "{} does not match its declared format or dimensions",
                self.name
            ));
        }
        Ok(())
    }
}

/// One "texture.<stage>.<sampler>" entry with raw 2D or 3D data.
#[derive(Clone, Debug, PartialEq)]
pub struct Volume {
    prefix: String,
    sampler: String,
    pub path: String,
    pub size: [u32; 3],
    pub format: &'static str,
    /// Filtering from the ".mcmeta" file beside the data.
    pub clamp: bool,
    pub blur: bool,
}

impl Volume {
    fn parse(prefix: &str, sampler: &str, spec: &str, files: &Sources) -> Result<Self> {
        let words: Vec<_> = spec.split_whitespace().collect();
        let (path, internal, x, y, depth, channels, ty) = match words.as_slice() {
            [path, "TEXTURE_3D", internal, x, y, z, channels, ty] => {
                (path, internal, x, y, dimension(z)?, channels, ty)
            }
            [path, "TEXTURE_2D", internal, x, y, channels, ty] => {
                (path, internal, x, y, 0, channels, ty)
            }
            _ => return Err("malformed raw texture".into()),
        };
        let format = match (*internal, *channels, *ty) {
            ("R8", "RED", "UNSIGNED_BYTE") => "R8_UNORM",
            ("RGBA8", "RGBA", "UNSIGNED_BYTE") => "RGBA8_UNORM",
            ("RGBA16F", "RGBA", "HALF_FLOAT") => "RGBA16_FLOAT",
            ("RGB16F", "RGB", "HALF_FLOAT") => "RGB16_FLOAT",
            _ => return Err("unsupported raw volume format".into()),
        };
        let size = [dimension(x)?, dimension(y)?, depth];
        let texels: u64 = size.iter().map(|n| u64::from((*n).max(1))).product();
        let limit = if depth == 0 { 4096 } else { 256 };
        if size.iter().any(|n| *n > limit) || texels > 2 << 20 {
            return Err("volume exceeds the texture budget".into());
        }
        let options: String = files
            .get(&format!("{path}.mcmeta"))
            .map(|text| text.chars().filter(|c| !c.is_whitespace()).collect())
            .unwrap_or_default();
        Ok(Self {
            prefix: prefix.into(),
            sampler: sampler.into(),
            path: (*path).into(),
            size,
            format,
            clamp: options.contains(r#""clamp":true"#),
            blur: !options.contains(r#""blur":false"#),
        })
    }
}

fn dimension(text: &str) -> Result<u32> {
    text.parse()
        .ok()
        .filter(|n| (1..=16384).contains(n))
        .ok_or_else(|| format!("invalid size {}", clip(text)))
}

fn flag(text: &str) -> Result<bool> {
    text.parse()
        .map_err(|_| format!("expected true or false instead of {}", clip(text)))
}

/// Sampler name of images that shaders only load and store.
const UNSAMPLED: &str = "none";

/// Everything declared, including entries that cannot work. Those only matter to programs that use them.
#[derive(Default)]
pub struct Images {
    pub images: Vec<Image>,
    pub volumes: Vec<Volume>,
    refused: BTreeMap<String, String>,
}

impl Images {
    pub fn parse(props: &[(String, String)], files: &Sources) -> Result<Self> {
        let mut all = Self::default();
        for (key, spec) in props {
            if let Some(name) = key.strip_prefix("image.") {
                match Image::parse(name, spec) {
                    Ok(image) => {
                        // A later entry replaces an earlier one, like any property.
                        all.images.retain(|i| i.name != image.name);
                        if all
                            .images
                            .iter()
                            .any(|i| i.sampler == image.sampler || i.name == image.sampler)
                            && image.sampler != UNSAMPLED
                        {
                            return Err(format!("Two images share the name {}", image.sampler));
                        }
                        all.images.push(image);
                    }
                    Err(reason) => {
                        let sampler = spec.split_whitespace().next().unwrap_or_default();
                        let reason = format!("image {}: {reason}", clip(name));
                        all.refused.insert(sampler.into(), reason.clone());
                        all.refused.insert(name.into(), reason);
                    }
                }
            } else if let Some((prefix, name)) =
                key.strip_prefix("texture.").and_then(|s| s.split_once('.'))
                && matches!(
                    spec.split_whitespace().nth(1),
                    Some("TEXTURE_2D" | "TEXTURE_3D")
                )
            {
                // Packs append ".1" to declare a volume beside a 2D texture of the same name.
                let sampler = name.split_once('.').map_or(name, |(base, _)| base);
                match Volume::parse(prefix, sampler, spec, files) {
                    Ok(volume) => {
                        all.volumes.retain(|v| {
                            v.prefix != prefix
                                || v.sampler != sampler
                                || (v.size[2] == 0) != (volume.size[2] == 0)
                        });
                        all.volumes.push(volume);
                    }
                    Err(reason) => {
                        all.refused
                            .insert(sampler.into(), format!("{}: {reason}", clip(key)));
                    }
                }
            }
            if all.images.len() > MAX_IMAGES || all.volumes.len() > MAX_TEXTURES {
                return Err("Too many images or raw volumes".into());
            }
        }
        Ok(all)
    }

    pub fn scope<'a>(&'a self, program: &'a str) -> Scope<'a> {
        Scope {
            props: &[],
            images: Some(self),
            program,
        }
    }

    /// Bound the memory of the images that programs use.
    pub fn check_budget<'a>(used: impl Iterator<Item = &'a Image>) -> Result<()> {
        let bytes: u64 = used.map(Image::bytes).sum();
        if bytes > MAX_BYTES {
            return Err(format!(
                "Custom images need {} MiB, more than {} MiB",
                bytes >> 20,
                MAX_BYTES >> 20
            ));
        }
        Ok(())
    }
}

/// The images one program can name.
#[derive(Clone, Copy, Default)]
pub struct Scope<'a> {
    pub props: &'a [(String, String)],
    images: Option<&'a Images>,
    program: &'a str,
}

impl Scope<'_> {
    /// Resource behind a sampler, or none when only the renderer's own images can match.
    pub fn sampler(&self, name: &str, ty: &str) -> Result<Option<String>> {
        let Some(all) = self.images else {
            return Ok(None);
        };
        let ty = sampler_type(ty);
        if let Some(image) = all
            .images
            .iter()
            .find(|i| i.sampler == name && name != UNSAMPLED)
        {
            image.check(ty)?;
            return Ok(Some(image.resource()));
        }
        if let Some(("", volume_sampler)) = ty {
            let volume = all.volumes.iter().rposition(|v| {
                v.sampler == name
                    && (v.size[2] != 0) == volume_sampler
                    && self.program.starts_with(&v.prefix)
            });
            if let Some(index) = volume {
                return Ok(Some(format!("volume{index}")));
            }
        }
        // The renderer has only 2D images with floating-point values.
        match all.refused.get(name) {
            Some(reason) if ty != Some(("", false)) || !known(name) => Err(reason.clone()),
            _ => Ok(None),
        }
    }

    /// Resource and complete declaration of a storage image. "written" is the pack's own format qualifier.
    pub fn image(
        &self,
        name: &str,
        ty: &str,
        memory: &[&str],
        written: Option<&str>,
        binding: u32,
    ) -> Result<(String, String)> {
        let all = self.images.ok_or("Storage images are unsupported")?;
        if let Some(index) = name
            .strip_prefix("colorimg")
            .and_then(|s| s.parse::<u8>().ok())
            .filter(|n| *n < 32)
        {
            let format = match (ty, written) {
                ("uimage2D", Some("r32ui")) => "R32_UINT",
                ("image2D", Some("rgba8")) => "RGBA8_UNORM",
                ("image2D", Some("rgba16f")) => "RGBA16_FLOAT",
                _ => return Err(format!("Unsupported format for {name}")),
            };
            return Ok((
                format!("colorimg{index}.{format}"),
                format!(
                    "layout({},set=0,binding={binding}) {} uniform {ty} {name};\n",
                    written.unwrap(),
                    memory.join(" ")
                ),
            ));
        }
        let image = all.images.iter().find(|i| i.name == name);
        let image = image.ok_or_else(|| {
            let reason = all.refused.get(name).cloned();
            reason.unwrap_or_else(|| format!("Unbound image {}", clip(name)))
        })?;
        image.check(image_type(ty))?;
        if written.is_some_and(|f| f != image.qualifier) {
            return Err(format!("{name} is declared as {}", image.qualifier));
        }
        // Parameters cannot carry a format, so a declared one would not match them. Only writes may omit it.
        let format = if written.is_none() && memory.contains(&"writeonly") {
            String::new()
        } else {
            format!("{},", image.qualifier)
        };
        let code = format!(
            "layout({format}set=0,binding={binding}) {} uniform {ty} {name};\n",
            memory.join(" ")
        );
        Ok((image.resource(), code))
    }
}

fn known(name: &str) -> bool {
    crate::glsl::resource(name) != "missing"
}

#[cfg(test)]
mod tests {
    use super::*;

    fn parse(props: &[(&str, &str)]) -> Images {
        let props: Vec<_> = props
            .iter()
            .map(|(k, v)| ((*k).to_owned(), (*v).to_owned()))
            .collect();
        let meta = r#"{ "texture": { "blur": true, "clamp" : true } }"#;
        let files = Sources::from([("lut.dat.mcmeta".to_owned(), meta.to_owned())]);
        Images::parse(&props, &files).unwrap()
    }

    #[test]
    fn reads_float_and_integer_images() {
        let all = parse(&[
            (
                "image.voxels",
                "voxel_sampler red_integer r8ui unsigned_byte true false 128 64 32",
            ),
            (
                "image.table",
                "table_sampler rgba rgba16f half_float false false 48 2",
            ),
        ]);
        let [voxels, table] = all.images.as_slice() else {
            panic!()
        };
        assert_eq!(
            (voxels.size, voxels.format, voxels.clear, voxels.bytes()),
            ([128, 64, 32], "R8_UINT", true, 128 * 64 * 32)
        );
        assert_eq!(
            (table.size, table.format, table.clear, table.bytes()),
            ([48, 2, 0], "RGBA16_FLOAT", false, 768)
        );
        let scope = all.scope("shadow");
        assert_eq!(
            scope
                .sampler("voxel_sampler", "usampler3D")
                .unwrap()
                .unwrap(),
            "image.voxels"
        );
        for wrong in ["sampler3D", "isampler3D", "usampler2D"] {
            assert!(scope.sampler("voxel_sampler", wrong).is_err());
        }
        let store = |memory: &[&str], format| {
            scope
                .image("voxels", "uimage3D", memory, format, 40)
                .map(|(_, code)| code)
        };
        assert!(
            store(&["writeonly"], None)
                .unwrap()
                .starts_with("layout(set=0,binding=40) writeonly")
        );
        assert!(store(&[], None).unwrap().starts_with("layout(r8ui,"));
        assert!(store(&[], Some("r32ui")).is_err());
        assert!(scope.image("voxels", "image3D", &[], None, 40).is_err());
        assert!(scope.image("other", "image3D", &[], None, 40).is_err());
    }

    #[test]
    fn unusable_images_only_fail_where_they_are_used() {
        for spec in [
            "field rgba rgba8 unsigned_byte true false 0 8 8",
            "field rgba rgba8 unsigned_byte true false 8 1 513",
            "field rgba rgba8 unsigned_byte true false 8",
            "field rgba rgba8 unsigned_byte true true 1.0 1.0",
            "field rgba r8ui unsigned_byte true false 8 8 8",
            "field rgba rgb8 unsigned_byte true false 8 8 8",
            "field rgba rgba8 unsigned_byte maybe false 8 8 8",
            "field",
        ] {
            let all = parse(&[("image.density", spec)]);
            let scope = all.scope("composite");
            assert!(all.images.is_empty(), "{spec}");
            assert!(scope.sampler("field", "sampler3D").is_err());
            assert!(scope.sampler("other", "sampler3D").unwrap().is_none());
            assert!(scope.image("density", "image3D", &[], None, 40).is_err());
        }
        let hidden = parse(&[
            ("image.a", "none red r8 unsigned_byte true false 8 8"),
            ("image.b", "none red r8 unsigned_byte true false 8 8"),
        ]);
        assert_eq!(hidden.images.len(), 2);
        assert!(
            hidden
                .scope("final")
                .sampler("none", "sampler2D")
                .unwrap()
                .is_none()
        );
        let big = "field rgba rgba16f half_float true false 256 256 256";
        let all = parse(&[
            ("image.a", big),
            ("image.b", &big.replace("field", "g")),
            ("image.c", &big.replace("field", "h")),
            ("image.d", &big.replace("field", "i")),
            ("image.e", &big.replace("field", "j")),
        ]);
        assert!(Images::check_budget(all.images[..4].iter()).is_ok());
        assert!(Images::check_budget(all.images.iter()).is_err());
    }

    #[test]
    fn raw_textures_share_a_name_across_dimensions() {
        let all = parse(&[
            (
                "texture.composite.lut",
                "a.dat TEXTURE_2D R8 1024 32 RED UNSIGNED_BYTE",
            ),
            (
                "texture.composite.lut.1",
                "b.dat TEXTURE_3D R8 8 8 8 RED UNSIGNED_BYTE",
            ),
        ]);
        let scope = all.scope("composite2");
        assert_eq!(
            scope.sampler("lut", "sampler2D").unwrap().as_deref(),
            Some("volume0")
        );
        assert_eq!(
            scope.sampler("lut", "sampler3D").unwrap().as_deref(),
            Some("volume1")
        );
        assert_eq!(all.volumes[0].size, [1024, 32, 0]);
        let big = parse(&[(
            "texture.composite.lut",
            "a.dat TEXTURE_2D R8 4096 4096 RED UNSIGNED_BYTE",
        )]);
        assert!(big.scope("composite").sampler("lut", "sampler2D").is_err());
    }

    #[test]
    fn volumes_depend_on_stage_dimensions_and_filtering() {
        let all = parse(&[
            (
                "texture.deferred.colortex6.1",
                "noise.dat TEXTURE_3D R8 64 64 64 RED UNSIGNED_BYTE",
            ),
            (
                "texture.composite.colortex0",
                "lut.dat TEXTURE_3D RGB16F 32 64 32 RGB HALF_FLOAT",
            ),
            (
                "texture.composite.colortex3",
                "lut.dat TEXTURE_3D R8 512 1 1 RED UNSIGNED_BYTE",
            ),
        ]);
        let find = |program, name, ty| all.scope(program).sampler(name, ty);
        assert_eq!(
            find("deferred4", "colortex6", "sampler3D")
                .unwrap()
                .unwrap(),
            "volume0"
        );
        assert!(
            find("deferred4", "colortex6", "sampler2D")
                .unwrap()
                .is_none()
        );
        assert!(
            find("composite", "colortex6", "sampler3D")
                .unwrap()
                .is_none()
        );
        assert!(find("composite", "colortex3", "sampler3D").is_err());
        assert!(
            find("composite", "colortex3", "sampler2D")
                .unwrap()
                .is_none()
        );
        assert_eq!((all.volumes[0].clamp, all.volumes[0].blur), (false, true));
        assert_eq!((all.volumes[1].clamp, all.volumes[1].blur), (true, true));
    }
}
