//! Test geometry, rays and the hits they must produce. Plain data, no Vulkan calls.

/// Every scene of the probe rebuilds one TLAS with at most this many instances.
pub const INSTANCES: usize = 3;
const REACH: f32 = 10.0;
/// Width and height of the test picture. They differ, so swapped axes cannot pass.
pub const PICTURE: [u32; 2] = [48, 36];
/// One letter per block and side, one line per row. Dots are misses.
const MASK: &str = include_str!("mask.txt");
const NO_HIT: u32 = u32::MAX;

/// Blocks in the picture. Their visible sides +X, +Y and +Z take three letters each.
const PICTURED: [u32; 3] = [50, 100, 150];
const LETTERS: &[u8; 9] = b"abcdefghi";

/// Matches `Ray` in the built-in shader (std430).
#[repr(C)]
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Ray {
    origin: [f32; 3],
    min: f32,
    direction: [f32; 3],
    max: f32,
}

/// Matches `Hit` in the built-in shader. A miss leaves the first value at `NO_HIT`.
#[repr(C)]
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Hit {
    instance: u32,
    primitive: u32,
    distance: f32,
}

impl Hit {
    /// Written before submission, so a shader that never ran cannot pass for a miss.
    pub const UNWRITTEN: Hit = Hit {
        instance: NO_HIT - 1,
        primitive: 0,
        distance: 0.0,
    };
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Shape {
    Triangle,
    Cube,
}

pub struct Instance {
    pub shape: Shape,
    pub id: u32,
    pub offset: [f32; 3],
}

/// The instance, the face and the distance to it.
type Expected = Option<(u32, u32, f32)>;

pub struct Scene {
    pub name: &'static str,
    pub instances: Vec<Instance>,
    pub rays: Vec<Ray>,
    expected: Vec<Expected>,
    /// The scene draws the picture, which has one ray per pixel.
    pub picture: bool,
}

impl Shape {
    /// Triangle corners without an index buffer.
    pub fn vertices(self) -> Vec<[f32; 3]> {
        match self {
            Shape::Triangle => vec![[-1., -1., 0.], [1., -1., 0.], [0., 1., 0.]],
            // A full block from 0 to 1. Faces run -X, +X, -Y, +Y, -Z, +Z with two triangles each.
            Shape::Cube => (0..6)
                .flat_map(|face| {
                    [[0., 0.], [1., 0.], [1., 1.], [0., 0.], [1., 1.], [0., 1.]]
                        .map(|[u, v]| on_face(face, (face % 2) as f32, u, v))
                })
                .collect(),
        }
    }

    fn face(self, primitive: u32) -> u32 {
        match self {
            Shape::Triangle => primitive,
            Shape::Cube => primitive / 2,
        }
    }
}

/// A point at `depth` along the face's axis and at `u`, `v` along the other two.
fn on_face(face: usize, depth: f32, u: f32, v: f32) -> [f32; 3] {
    let axis = face / 2;
    let mut point = [0.0; 3];
    point[axis] = depth;
    point[(axis + 1) % 3] = u;
    point[(axis + 2) % 3] = v;
    point
}

fn ray(origin: [f32; 3], direction: [f32; 3]) -> Ray {
    Ray {
        origin,
        min: 0.001,
        direction,
        max: REACH,
    }
}

fn scene(name: &'static str, instances: Vec<Instance>, rays: Vec<(Ray, Expected)>) -> Scene {
    let (rays, expected) = rays.into_iter().unzip();
    Scene {
        name,
        instances,
        rays,
        expected,
        picture: false,
    }
}

fn triangle(name: &'static str, x: f32, hits: [bool; 2]) -> Scene {
    let rays = [0.0, 4.0]
        .into_iter()
        .zip(hits)
        .map(|(x, hit)| (ray([x, 0., 1.], [0., 0., -1.]), hit.then_some((0, 0, 1.0))));
    scene(
        name,
        vec![Instance {
            shape: Shape::Triangle,
            id: 0,
            offset: [x, 0., 0.],
        }],
        rays.collect(),
    )
}

/// Every side of a block away from the origin, plus rays just outside each of its edges.
fn sides() -> Scene {
    let offset = [3.0, -2.0, 5.0];
    let mut rays = Vec::new();
    for face in 0..6 {
        let (start, step) = if face % 2 == 0 {
            (-1.5, 1.)
        } else {
            (2.5, -1.)
        };
        // Off the diagonal that both triangles of a face share.
        for (u, v, hit) in [
            (0.3, 0.6, true),
            (-0.01, 0.6, false),
            (1.01, 0.6, false),
            (0.3, -0.01, false),
            (0.3, 1.01, false),
        ] {
            let local = on_face(face, start, u, v);
            let origin = std::array::from_fn(|i| local[i] + offset[i]);
            let expected = hit.then_some((5, face as u32, 1.5));
            rays.push((ray(origin, on_face(face, step, 0., 0.)), expected));
        }
    }
    scene("block sides", vec![block(5, offset)], rays)
}

fn block(id: u32, offset: [f32; 3]) -> Instance {
    Instance {
        shape: Shape::Cube,
        id,
        offset,
    }
}

/// Rays through a cluster of overlapping blocks, which every scene below shares.
fn through(hits: [Expected; 8]) -> Vec<(Ray, Expected)> {
    let (down, up) = ([0., 0., -1.], [0., 0., 1.]);
    let rays = [
        ray([0.2, 0.3, 4.], down),
        ray([0.7, 0.2, 4.], down),
        ray([0.6, 0.8, 4.], down),
        ray([0.3, 0.8, 4.], down),
        ray([0.3, 1.2, 4.], down),
        ray([0.6, 0.8, -3.], up),
        ray([-2., 0.8, 0.4], [1., 0., 0.]),
        ray([4.2, 0.3, 4.], down),
    ];
    rays.into_iter().zip(hits).collect()
}

/// The closest block must win from either direction, whatever its place in the instance list.
fn overlapping() -> Scene {
    let blocks = vec![
        block(7, [0., 0., 0.]),
        block(11, [0.5, 0., 0.25]),
        block(23, [0.25, 0.5, -0.5]),
    ];
    let hits = [
        Some((7, 5, 3.0)),
        Some((11, 5, 2.75)),
        Some((11, 5, 2.75)),
        Some((7, 5, 3.0)),
        Some((23, 5, 3.5)),
        Some((23, 4, 2.5)),
        Some((7, 0, 2.0)),
        None,
    ];
    scene("overlapping blocks", blocks, through(hits))
}

/// Block 7 moved away and block 11 is gone. Their old places must let rays through.
fn changed() -> Scene {
    let blocks = vec![block(7, [4., 0., 0.]), block(23, [0.25, 0.5, -0.5])];
    let hits = [
        None,
        None,
        Some((23, 5, 3.5)),
        Some((23, 5, 3.5)),
        Some((23, 5, 3.5)),
        Some((23, 4, 2.5)),
        Some((23, 0, 2.25)),
        Some((7, 5, 3.0)),
    ];
    scene("moved and removed blocks", blocks, through(hits))
}

/// A view from above onto three overlapping blocks, where no two sides share a plane.
fn picture() -> Scene {
    let direction = unit([-0.6, -0.5, -0.7]);
    let right = unit(cross(direction, [0., 1., 0.]));
    let up = cross(right, direction);
    let [width, height] = PICTURE;
    let rays = (0..width * height).map(|i| {
        let x = ((i % width) as f32 + 0.5 - width as f32 / 2.0) * 0.07;
        let y = (height as f32 / 2.0 - (i / width) as f32 - 0.5) * 0.07;
        let center = [0.7, 0.45, 0.4];
        let origin =
            std::array::from_fn(|a| center[a] + right[a] * x + up[a] * y - direction[a] * 5.0);
        ray(origin, direction)
    });
    Scene {
        name: "picture",
        instances: vec![
            block(PICTURED[0], [0., 0., 0.]),
            block(PICTURED[1], [0.5, -0.25, 0.25]),
            block(PICTURED[2], [0.25, 0.5, -0.5]),
        ],
        rays: rays.collect(),
        expected: Vec::new(),
        picture: true,
    }
}

fn cross(a: [f32; 3], b: [f32; 3]) -> [f32; 3] {
    std::array::from_fn(|i| {
        let (j, k) = ((i + 1) % 3, (i + 2) % 3);
        a[j] * b[k] - a[k] * b[j]
    })
}

fn unit(v: [f32; 3]) -> [f32; 3] {
    let length = v.iter().map(|c| c * c).sum::<f32>().sqrt();
    v.map(|c| c / length)
}

/// The color the shader must write for a letter of the mask.
fn color(letter: u8) -> Option<[u8; 4]> {
    if letter == b'.' {
        return Some([0, 0, 0, 255]);
    }
    let index = LETTERS.iter().position(|&l| l == letter)?;
    let (block, side) = (PICTURED[index / 3], index % 3 * 2 + 1);
    Some([block as u8, side as u8, 255, 255])
}

/// Compares an RGBA readback against the fixed mask.
pub fn verify_picture(pixels: &[[u8; 4]]) -> Result<(), String> {
    let letters: Vec<u8> = MASK.lines().flat_map(str::bytes).collect();
    if letters.len() != pixels.len() {
        return Err("Unexpected picture size".into());
    }
    let wrong: Vec<_> = (0..pixels.len())
        .filter(|&i| color(letters[i]) != Some(pixels[i]))
        .collect();
    let Some(&first) = wrong.first() else {
        return Ok(());
    };
    let width = PICTURE[0] as usize;
    Err(format!(
        "{} wrong pixels, first at {}, {}: expected {:?}, got {:?}",
        wrong.len(),
        first % width,
        first / width,
        color(letters[first]),
        pixels[first]
    ))
}

/// Scenes in submission order.
pub fn scenes() -> Vec<Scene> {
    vec![
        triangle("triangle", 0., [true, false]),
        triangle("moved triangle", 4., [false, true]),
        sides(),
        overlapping(),
        changed(),
        scene("empty scene", Vec::new(), through([None; 8])),
        picture(),
    ]
}

impl Scene {
    pub fn verify(&self, hits: &[Hit]) -> Result<(), String> {
        if hits.len() != self.expected.len() {
            return Err(format!("Unexpected ray count in {}", self.name));
        }
        for (i, (hit, &expected)) in hits.iter().zip(&self.expected).enumerate() {
            let correct = match expected {
                None => hit.instance == NO_HIT,
                Some((id, face, distance)) => self.instances.iter().any(|instance| {
                    instance.id == id
                        && hit.instance == id
                        && instance.shape.face(hit.primitive) == face
                        && (hit.distance - distance).abs() < 1e-3
                }),
            };
            if !correct {
                return Err(format!(
                    "Ray {i} in {}: expected {expected:?}, got {hit:?}",
                    self.name
                ));
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const MISS: Hit = Hit {
        instance: NO_HIT,
        primitive: 0,
        distance: 0.0,
    };

    /// The hits a correct GPU returns.
    fn answers(scene: &Scene) -> Vec<Hit> {
        let hit = |(id, face, distance)| Hit {
            instance: id,
            primitive: if scene.instances.iter().all(|i| i.shape == Shape::Cube) {
                face * 2 + 1
            } else {
                face
            },
            distance,
        };
        let answers = scene.expected.iter();
        answers.map(|e| e.map_or(MISS, hit)).collect()
    }

    /// An independent slab test for blocks, to check the written expectations.
    fn trace(instances: &[Instance], ray: &Ray) -> Expected {
        let mut closest: Expected = None;
        for block in instances {
            let (mut near, mut far, mut face) = (f32::MIN, f32::MAX, 0);
            for axis in 0..3 {
                let (from, along) = (ray.origin[axis] - block.offset[axis], ray.direction[axis]);
                if along == 0.0 {
                    if !(0.0..=1.0).contains(&from) {
                        far = f32::MIN;
                    }
                    continue;
                }
                let (low, high) = (-from / along, (1.0 - from) / along);
                if low.min(high) > near {
                    near = low.min(high);
                    face = axis as u32 * 2 + u32::from(along < 0.0);
                }
                far = far.min(low.max(high));
            }
            if near <= far && near > 0.0 && closest.is_none_or(|(_, _, d)| near < d) {
                closest = Some((block.id, face, near));
            }
        }
        closest
    }

    #[test]
    fn expectations_match_the_geometry() {
        for scene in scenes() {
            assert!(scene.instances.len() <= INSTANCES);
            if scene.picture {
                continue;
            }
            assert_eq!(scene.rays.len(), scene.expected.len());
            if scene.instances.iter().any(|i| i.shape != Shape::Cube) {
                continue;
            }
            for (i, (ray, &expected)) in scene.rays.iter().zip(&scene.expected).enumerate() {
                let traced = trace(&scene.instances, ray);
                let name = scene.name;
                match (traced, expected) {
                    (Some(a), Some(b)) => {
                        assert_eq!((a.0, a.1), (b.0, b.1), "{name} ray {i}");
                        assert!((a.2 - b.2).abs() < 1e-5, "{name} ray {i}: {} {}", a.2, b.2);
                    }
                    _ => assert_eq!(traced, expected, "{name} ray {i}"),
                }
            }
        }
    }

    /// The mask as the slab test sees it, with the camera moved by `shift`.
    fn mask(shift: [f32; 3]) -> String {
        let scene = picture();
        let mut text = String::new();
        for (i, ray) in scene.rays.iter().enumerate() {
            let mut ray = *ray;
            ray.origin = std::array::from_fn(|a| ray.origin[a] + shift[a]);
            text.push(trace(&scene.instances, &ray).map_or('.', |(id, face, _)| {
                let block = PICTURED.iter().position(|&p| p == id).unwrap();
                char::from(LETTERS[block * 3 + face as usize / 2])
            }));
            if (i + 1).is_multiple_of(PICTURE[0] as usize) {
                text.push('\n');
            }
        }
        text
    }

    #[test]
    fn the_mask_matches_the_geometry() {
        let expected = MASK.replace('\r', "");
        // Small shifts give the same picture, so GPU rounding at an edge cannot change a pixel.
        for shift in [0.0, 1e-4, -1e-4] {
            for axis in 0..3 {
                let mut offset = [0.0; 3];
                offset[axis] = shift;
                let drawn = mask(offset);
                assert!(drawn == expected, "shift {offset:?}\n{drawn}");
            }
        }
        assert!(LETTERS.iter().all(|&l| expected.contains(char::from(l))));
        let rows: Vec<_> = expected.lines().collect();
        assert_eq!(rows.len(), PICTURE[1] as usize);
        assert!(rows.iter().all(|r| r.len() == PICTURE[0] as usize));
    }

    #[test]
    fn rejects_wrong_pictures() {
        let width = PICTURE[0] as usize;
        let good: Vec<_> = MASK
            .lines()
            .flat_map(str::bytes)
            .map(|l| color(l).unwrap())
            .collect();
        verify_picture(&good).unwrap();
        let mirrored = good.chunks(width).flat_map(|r| r.iter().rev().copied());
        let flipped = good.chunks(width).rev().flatten().copied();
        for bad in [
            mirrored.collect(),
            flipped.collect(),
            good[1..].to_vec(),
            vec![[0, 0, 0, 255]; good.len()],
            vec![[0; 4]; good.len()],
        ] {
            assert!(verify_picture(&bad).is_err());
        }
        for i in 0..good.len() {
            let mut bad = good.clone();
            bad[i][1] ^= 1;
            assert!(verify_picture(&bad).is_err());
        }
    }

    #[test]
    fn cube_faces_lie_on_their_planes() {
        let corners = Shape::Cube.vertices();
        assert_eq!(corners.len(), 36);
        for (i, corner) in corners.iter().enumerate() {
            let face = i / 6;
            assert_eq!(corner[face / 2], (face % 2) as f32);
        }
    }

    #[test]
    fn rejects_wrong_hits() {
        for scene in scenes().into_iter().filter(|s| !s.picture) {
            let good = answers(&scene);
            scene.verify(&good).unwrap();
            assert!(scene.verify(&good[1..]).is_err());
            for i in 0..good.len() {
                let mut wrong = vec![Hit::UNWRITTEN];
                if good[i] == MISS {
                    wrong.push(Hit {
                        instance: 0,
                        ..MISS
                    });
                } else {
                    wrong.push(MISS);
                    wrong.push(Hit {
                        instance: good[i].instance + 1,
                        ..good[i]
                    });
                    wrong.push(Hit {
                        primitive: good[i].primitive + 2,
                        ..good[i]
                    });
                    wrong.push(Hit {
                        distance: good[i].distance + 0.01,
                        ..good[i]
                    });
                    wrong.push(Hit {
                        distance: f32::NAN,
                        ..good[i]
                    });
                }
                for hit in wrong {
                    let mut hits = good.clone();
                    hits[i] = hit;
                    assert!(
                        scene.verify(&hits).is_err(),
                        "{} ray {i} {hit:?}",
                        scene.name
                    );
                }
            }
        }
    }
}
