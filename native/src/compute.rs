//! Lower independent image kernels to raster passes. A fragment owns exactly one texel.
//! No arbitrary stores, shared memory, barriers or extra device features reach Vulkan.
use crate::preprocess::{identifier, tokenize};

type Result<T> = std::result::Result<T, String>;

pub struct Volume {
    image: String,
    sampler: String,
    pub size: [usize; 3],
    pub format: String,
}

fn tokens(code: &str) -> Result<Vec<String>> {
    if code.len() > 1 << 20 {
        return Err("Image program too large".into());
    }
    Ok(tokenize(code).into_iter().filter(|s| s != " ").collect())
}

fn dimensions(values: [&str; 3]) -> Result<[usize; 3]> {
    let size = values.map(|s| s.parse::<usize>().unwrap_or(0));
    if !size.iter().all(|d| (1..=256).contains(d))
        || size[1] * size[2] > 8192
        || size.iter().product::<usize>() > 2_097_152
    {
        return Err("Volume exceeds image budget".into());
    }
    Ok(size)
}

impl Volume {
    pub fn parse(props: &[(String, String)]) -> Result<Option<Self>> {
        let mut volume = None;
        for (key, value) in props {
            let Some(image) = key.strip_prefix("image.") else {
                continue;
            };
            let words: Vec<_> = value.split_whitespace().collect();
            let [sampler, "rgba", format, ty, "true", "false", x, y, z] = words.as_slice() else {
                return Err("Expected a fixed, cleared RGBA volume".into());
            };
            if volume.is_some() || !identifier(image) || !identifier(sampler) || image == *sampler {
                return Err("Expected one named volume".into());
            }
            let format = match (*format, *ty) {
                ("rgba8", "unsigned_byte") => "RGBA8_UNORM",
                ("rgba16f", "half_float") => "RGBA16_FLOAT",
                _ => return Err("Unsupported volume format".into()),
            };
            let size = dimensions([x, y, z])?;
            volume = Some(Self {
                image: image.into(),
                sampler: (*sampler).into(),
                size,
                format: format.into(),
            });
        }
        Ok(volume)
    }

    pub fn raw(sampler: &str, spec: &str) -> Result<Self> {
        let words: Vec<_> = spec.split_whitespace().collect();
        let [_, "TEXTURE_3D", internal, x, y, z, channels, ty] = words.as_slice() else {
            return Err("Malformed TEXTURE_3D".into());
        };
        let format = match (*internal, *channels, *ty) {
            ("R8", "RED", "UNSIGNED_BYTE") => "R8_UNORM",
            ("RGBA8", "RGBA", "UNSIGNED_BYTE") => "RGBA8_UNORM",
            ("RGBA16F", "RGBA", "HALF_FLOAT") => "RGBA16_FLOAT",
            ("RGB16F", "RGB", "HALF_FLOAT") => "RGB16_FLOAT",
            _ => return Err("Unsupported raw volume format".into()),
        };
        let size = dimensions([x, y, z])?;
        Ok(Self {
            image: String::new(),
            sampler: sampler.into(),
            size,
            format: format.into(),
        })
    }

    // Store consecutive Z slices in rows. Clamp each bilinear lookup to its own slice.
    pub fn sample(&self, code: &str) -> Result<String> {
        if !code.contains("sampler3D") || !code.contains(&self.sampler) {
            return Ok(code.into());
        }
        let t = tokens(code)?;
        let mut out = String::new();
        let mut i = 0;
        let [x, y, z] = self.size;
        let mut declared = false;
        let resource = if self.image.is_empty() {
            self.sampler.as_str()
        } else {
            "colortex31"
        };
        let function = format!("sampleVolume_{resource}");
        while i < t.len() {
            let s = &t[i..];
            if s.len() >= 4
                && s[0] == "uniform"
                && s[1] == "sampler3D"
                && s[2] == self.sampler
                && s[3] == ";"
                && !declared
            {
                declared = true;
                out.push_str(&format!("uniform sampler2D {resource};
                vec4 {function}(vec3 p) {{
                    vec3 size3 = vec3({x},{y},{z});
                    vec3 q = clamp(p*size3-0.5,vec3(0.0),size3-1.0);
                    vec2 a = (q.xy+0.5)/size3.xy;
                    vec2 lo = vec2(a.x,(a.y+floor(q.z))/size3.z);
                    vec2 hi = vec2(a.x,(a.y+ceil(q.z))/size3.z);
                    return mix(textureLod({resource},lo,0.0),textureLod({resource},hi,0.0),fract(q.z));
                }} "));
                i += 4;
            } else if s.len() >= 4
                && matches!(s[0].as_str(), "texture" | "texture3D")
                && s[1] == "("
                && s[2] == self.sampler
                && s[3] == ","
            {
                out.push_str(&function);
                out.push_str(" ( ");
                i += 4;
            } else {
                if s[0] == self.sampler {
                    return Err("Unsupported volume lookup".into());
                }
                out.push_str(&s[0]);
                out.push(' ');
                i += 1;
            }
        }
        Ok(out)
    }
}

pub fn lower(code: &str, volume: Option<&Volume>) -> Result<(String, u8)> {
    let t = tokens(code)?;
    let mut local = None;
    let mut domain = None;
    let mut target = None;
    let mut out = String::new();
    let mut i = 0;
    let mut stored = false;
    let mut brace_depth = 0usize;
    let mut invocation = "uvec3(gl_FragCoord.xy,0.0)".to_owned();
    while i < t.len() {
        let s = &t[i..];
        if s[0] == "layout"
            || (s.len() > 2
                && s[0] == "const"
                && matches!(s[2].as_str(), "workGroups" | "workGroupsRender"))
        {
            let end = s
                .iter()
                .position(|v| v == ";")
                .ok_or("Missing kernel declaration terminator")?;
            let line = s[..end].join("");
            if line.len() > 256 {
                return Err("Kernel declaration too large".into());
            }
            if let Some(args) = line
                .strip_prefix("layout(")
                .and_then(|v| v.strip_suffix(")in"))
            {
                if local.is_some() {
                    return Err("Duplicate group layout".into());
                }
                let mut dims = [1usize; 3];
                let mut assigned = [false; 3];
                for item in args.split(',') {
                    let (key, value) = item.split_once('=').ok_or("Invalid local size")?;
                    let axis = match key {
                        "local_size_x" => 0,
                        "local_size_y" => 1,
                        "local_size_z" => 2,
                        _ => return Err("Unknown group layout".into()),
                    };
                    if std::mem::replace(&mut assigned[axis], true) {
                        return Err("Duplicate local size".into());
                    }
                    dims[axis] = value
                        .parse()
                        .ok()
                        .filter(|v| (1..=128).contains(v))
                        .ok_or("Invalid local size")?;
                }
                if dims.iter().product::<usize>() > 1024 {
                    return Err("Invalid workgroup".into());
                }
                local = Some(dims);
            } else if line.starts_with("const") {
                if domain.replace(line).is_some() {
                    return Err("Duplicate dispatch size".into());
                }
            } else {
                if target.is_some() {
                    return Err("Only one write-only image is supported".into());
                }
                let kind = s[..end]
                    .iter()
                    .position(|v| v == "image2D" || v == "image3D")
                    .ok_or("Unsupported compute layout")?;
                if kind + 2 != end
                    || !matches!(
                        s[..kind].join("").as_str(),
                        "layout(rgba8)uniformwriteonly"
                            | "layout(rgba8)writeonlyuniform"
                            | "layout(rgba16f)uniformwriteonly"
                            | "layout(rgba16f)writeonlyuniform"
                    )
                {
                    return Err("Expected write-only RGBA image".into());
                }
                let name = &s[kind + 1];
                let index = if s[kind] == "image3D" {
                    let v = volume
                        .filter(|v| v.image == *name)
                        .ok_or("Missing volume declaration")?;
                    if (s[2] == "rgba16f") != (v.format == "RGBA16_FLOAT") {
                        return Err("Volume and writer formats disagree".into());
                    }
                    let [_, y, _] = v.size;
                    invocation = format!(
                        "uvec3(uint(gl_FragCoord.x),uint(gl_FragCoord.y)%{y}u,uint(gl_FragCoord.y)/{y}u)"
                    );
                    31
                } else {
                    name.strip_prefix("colorimg")
                        .and_then(|v| v.parse::<u8>().ok())
                        .filter(|v| *v < 31)
                        .ok_or("Expected colorimg0..30")?
                };
                target = Some((name, index));
            }
            i += end + 1;
        } else if s[0] == "imageStore" {
            let (name, index) = target.ok_or("Undeclared image")?;
            let coord: &[&str] = if index == 31 {
                &["ivec3", "(", "gl_GlobalInvocationID", ")", ","]
            } else {
                &["ivec2", "(", "gl_GlobalInvocationID", ".", "xy", ")", ","]
            };
            if brace_depth != 1
                || s.len() < 4 + coord.len() + 4
                || s[1] != "("
                || s[2] != *name
                || s[3] != ","
                || s[4..4 + coord.len()] != *coord
                || s[s.len() - 3..] != [")", ";", "}"]
                || i == 0
                || !matches!(t[i - 1].as_str(), "{" | ";")
            {
                return Err("Expected a final store to the invocation texel".into());
            }
            let start = 4 + coord.len();
            let value = &s[start..s.len() - 3];
            if value
                .iter()
                .any(|s| matches!(s.as_str(), ";" | "{" | "}" | "imageStore"))
            {
                return Err("Invalid store expression".into());
            }
            out.push_str("gl_FragColor = ");
            for token in value {
                out.push_str(if token == "gl_GlobalInvocationID" {
                    &invocation
                } else {
                    token
                });
                out.push(' ');
            }
            out.push_str("; }");
            stored = true;
            break;
        } else {
            if s[0] == "{" {
                brace_depth += 1;
            }
            if s[0] == "}" {
                brace_depth = brace_depth
                    .checked_sub(1)
                    .ok_or("Unbalanced compute braces")?;
            }
            match s[0].as_str() {
                "gl_GlobalInvocationID" => out.push_str(&invocation),
                "shared" | "barrier" | "return" | "discard" | "imageLoad" => {
                    return Err("Kernel requires independent texels".into());
                }
                other => out.push_str(other),
            }
            out.push(' ');
            i += 1;
        }
    }
    let dims = local.ok_or("Missing compute layout")?;
    let (_, index) = target.filter(|_| stored).ok_or("Missing image store")?;
    let domain = domain.as_deref().ok_or("Missing dispatch size")?;
    if index == 31 {
        let size = volume.ok_or("Missing volume")?.size;
        let groups: [usize; 3] = std::array::from_fn(|i| size[i] / dims[i]);
        let [x, y, z] = groups;
        if (0..3).any(|i| groups[i] * dims[i] != size[i])
            || domain != format!("constivec3workGroups=ivec3({x},{y},{z})")
        {
            return Err("Dispatch must cover the volume exactly".into());
        }
    } else if dims[2] != 1
        || !matches!(
            domain,
            "constvec2workGroupsRender=vec2(1.0)" | "constvec2workGroupsRender=vec2(1.0,1.0)"
        )
    {
        return Err("Expected full-resolution compute dispatch".into());
    }
    Ok((out, index))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn limits_volume_dimensions_and_dispatch() {
        let volume = |shape: &str| {
            Volume::parse(&[(
                "image.field".to_owned(),
                format!("density rgba rgba8 unsigned_byte true false {shape}"),
            )])
        };
        for invalid in ["0 8 8", "8 1 257", "1 256 256", "999999999999999999999 1 1"] {
            assert!(volume(invalid).is_err());
        }
        let v = volume("4 8 12").unwrap().unwrap();
        let code = "layout(local_size_x=4,local_size_y=4,local_size_z=4) in;
            const ivec3 workGroups=ivec3(1,2,3);
            layout(rgba8) uniform writeonly image3D field;
            void main(){imageStore(field,ivec3(gl_GlobalInvocationID),vec4(0.5));}";
        assert_eq!(lower(code, Some(&v)).unwrap().1, 31);
        for bad in [
            code.replace("1,2,3", "1,1,1"),
            code.replace("rgba8", "rgba16f"),
            code.replace("field", "other"),
        ] {
            assert!(lower(&bad, Some(&v)).is_err());
        }
    }
}
