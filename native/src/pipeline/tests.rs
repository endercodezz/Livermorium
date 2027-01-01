use super::names::buffer_size;
use super::*;

const COLOR: &str = "varying vec2 texcoord; uniform sampler2D colortex0; void main(){ gl_FragColor = texture2D(colortex0, texcoord); }";

fn sources(files: &[(&str, &str)]) -> Sources {
    files
        .iter()
        .map(|(k, v)| ((*k).to_owned(), (*v).to_owned()))
        .collect()
}

fn names(files: &Sources, dimension: &str, settings: &[(&str, &str)]) -> Vec<String> {
    plan(files, dimension, &settings.iter().copied().collect())
        .unwrap()
        .passes
        .into_iter()
        .map(|p| p.name)
        .collect()
}

#[test]
fn orders_and_selects_programs() {
    let files = sources(&[
        ("final.fsh", COLOR),
        ("composite10.fsh", COLOR),
        ("composite2.fsh", COLOR),
        ("deferred1.fsh", COLOR),
        ("gbuffers_water.fsh", "not compiled"),
        ("world-1/final.fsh", COLOR),
        ("lib/s.glsl", "#define BLOOM\n#ifdef BLOOM\n#endif"),
        (
            "shaders.properties",
            "program.composite2.enabled = BLOOM\nprofile.LOW = profile.BASE\nprofile.BASE = !BLOOM",
        ),
    ]);
    let world = "minecraft:overworld";
    assert_eq!(
        names(&files, world, &[]),
        ["deferred1", "composite2", "composite10", "final"]
    );
    assert_eq!(
        names(&files, world, &[("BLOOM", "false")]),
        ["deferred1", "composite10", "final"]
    );
    assert_eq!(names(&files, "minecraft:the_nether", &[]), ["final"]);
    assert_eq!(profiles(&files), ["LOW", "BASE"]);
    assert_eq!(
        names(
            &files,
            "minecraft:overworld",
            &[("@quality", "performance")]
        ),
        names(&files, "minecraft:overworld", &[("PROFILE", "LOW")])
    );
    let low = [("PROFILE", "LOW")];
    assert_eq!(
        names(&files, world, &low),
        ["deferred1", "composite10", "final"]
    );
    let both = [("PROFILE", "LOW"), ("BLOOM", "true")];
    assert_eq!(names(&files, world, &both).len(), 4);
}

#[test]
fn dlss_overrides_pack_aa_only_for_the_active_plan() {
    let files = sources(&[
        ("composite.fsh", COLOR),
        ("composite1.fsh", COLOR),
        (
            "final.fsh",
            "#define TAA\n#define FXAA\n#if defined(TAA) || defined(FXAA)\n#error duplicate AA\n#endif\nvoid main(){gl_FragColor=vec4(1.0);}",
        ),
        (
            "shaders.properties",
            "program.composite.enabled=TAA\nprogram.composite1.enabled=FXAA\nprofile.HIGH=FXAA",
        ),
    ]);
    let world = "minecraft:overworld";
    let mut settings = BTreeMap::from([
        ("PROFILE", "HIGH"),
        ("TAA", "true"),
        ("@fsr", "dlss_quality"),
    ]);
    settings.insert("@dlss", "true");
    let active = plan(&files, world, &settings).unwrap();
    assert_eq!(active.passes.len(), 1);
    assert_eq!(active.passes[0].name, "final");
    settings.remove("@dlss");
    let mut restored = files;
    let final_pass = restored.get_mut("final.fsh").unwrap();
    *final_pass = final_pass.replace("defined(", "!defined(");
    assert_eq!(plan(&restored, world, &settings).unwrap().passes.len(), 3);
}

#[test]
fn dlss_preserves_numeric_pack_options() {
    let files = sources(&[(
        "final.fsh",
        "#define TAA 1 //[0 1 2]\n#if TAA != 2\n#error lost numeric option\n#endif\nvoid main(){gl_FragColor=vec4(1.0);}",
    )]);
    let settings = BTreeMap::from([("@dlss", "true"), ("TAA", "2")]);
    plan(&files, "minecraft:overworld", &settings).unwrap();
}

#[test]
fn reads_buffers_flips_and_shadow_settings() {
    let shadowed = "varying vec2 texcoord; uniform sampler2DShadow shadowtex0; uniform sampler2D gaux1;
        const bool gaux1MipmapEnabled = true;
        /* const int colortex4Format = R11F_G11F_B10F; */ const bool colortex4Clear = false;
        const int shadowMapResolution = 2048; //[1024 2048]
        void main(){ /* RENDERTARGETS: 0,4 */ gl_FragData[0] = shadow2D(shadowtex0, vec3(texcoord, 0.5)); gl_FragData[1] = texture2D(gaux1, texcoord); }";
    let caster = "varying vec2 uv; uniform sampler2D tex; void main(){ gl_FragData[0] = texture2D(tex, uv); }";
    let files = sources(&[
        ("composite.fsh", shadowed),
        ("shadow.fsh", caster),
        (
            "shadow.vsh",
            "varying vec2 uv; void main(){ gl_Position = ftransform(); uv = gl_MultiTexCoord0.st; }",
        ),
        ("shaders.properties", "flip.composite.colortex0=false"),
    ]);
    let plan = plan(&files, "minecraft:overworld", &BTreeMap::new()).unwrap();
    assert_eq!(plan.passes[0].targets, [0, 4]);
    assert_eq!(plan.passes[0].flips, [4]);
    assert_eq!(plan.passes[0].mipmaps, [4]);
    assert_eq!(plan.buffers[&4].format, "RG11B10_FLOAT");
    assert!(!plan.buffers[&4].clear);
    let shadow = plan.shadow.unwrap();
    assert_eq!((shadow.size, shadow.distance), (2048, 160.0));
    assert_eq!(shadow.pass.targets, [0]);
    for (quality, expected) in [
        ("performance", (1024, 80.0)),
        ("balanced", (2048, 128.0)),
        ("ultra", (4096, 192.0)),
    ] {
        let settings = BTreeMap::from([("@quality", quality)]);
        let map = super::plan(&files, "minecraft:overworld", &settings)
            .unwrap()
            .shadow
            .unwrap();
        assert_eq!((map.size, map.distance), expected);
    }
}

#[test]
fn plans_terrain_and_water() {
    let vertex =
        "varying vec2 uv; void main(){ gl_Position = ftransform(); uv = gl_MultiTexCoord0.st; }";
    let solid = "varying vec2 uv; uniform sampler2D texture; void main(){ /* DRAWBUFFERS:03 */ gl_FragData[0] = texture2D(texture, uv); gl_FragData[1] = vec4(1.0); }";
    let mut files = sources(&[
        ("final.fsh", COLOR),
        ("gbuffers_terrain.vsh", vertex),
        ("gbuffers_terrain.fsh", solid),
        ("gbuffers_entities.fsh", "not compiled"),
        (
            "shaders.properties",
            "separateAo=true\nblend.gbuffers_water.colortex3=off",
        ),
        (
            "block.properties",
            "block.7=water oak_leaves:persistent=true",
        ),
    ]);
    let world = "minecraft:overworld";
    let run = |files: &Sources| plan(files, world, &BTreeMap::new()).unwrap();
    // Water falls back to the terrain program.
    let first = run(&files);
    assert_eq!(first.terrain.unwrap().targets, [0, 3]);
    assert_eq!(first.water.unwrap().name, "gbuffers_terrain");
    assert_eq!(first.blocks.len(), 2);
    assert_eq!(
        first.notes,
        ["gbuffers_entities: fragment: Incomplete shader source"]
    );

    files.insert("gbuffers_water.vsh".into(), vertex.into());
    files.insert("gbuffers_water.fsh".into(), solid.into());
    let water = run(&files).water.unwrap();
    assert!(water.blend[0].starts_with("SRC_ALPHA"));
    assert_eq!(water.blend[1], "");
    assert!(water.flips.is_empty());

    // Without a rule each layer has its own alpha limit. A pack's rule covers all of them.
    let layered = |files: &Sources| run(files).terrain.unwrap().fragment.contains("LvDraw");
    assert!(layered(&files));
    files.insert(
        "shaders.properties".into(),
        "alphaTest.gbuffers_terrain=GREATER 0.3".into(),
    );
    assert!(!layered(&files));

    // A broken terrain program leaves the whole world to the game.
    files.insert("gbuffers_terrain.fsh".into(), "not a shader".into());
    let broken = run(&files);
    assert!(broken.terrain.is_none() && broken.water.is_none());
    assert!(broken.notes[0].starts_with("gbuffers_terrain:"));
}

#[test]
fn shares_programs_between_features() {
    let vertex =
        "varying vec2 uv; void main(){ gl_Position = ftransform(); uv = gl_MultiTexCoord0.st; }";
    let color = "varying vec2 uv; uniform sampler2D texture; void main(){ gl_FragData[0] = texture2D(texture, uv); }";
    let lit = "varying vec2 uv; uniform sampler2D shadowtex0; void main(){ gl_FragData[0] = texture2D(shadowtex0, uv); }";
    let mut files = sources(&[
        ("final.fsh", COLOR),
        ("gbuffers_textured.vsh", vertex),
        ("gbuffers_textured.fsh", color),
        ("gbuffers_entities.vsh", vertex),
        ("gbuffers_entities.fsh", lit),
        ("shadow.vsh", vertex),
        ("shadow.fsh", color),
        ("entity.properties", "entity.12=creeper minecraft:pig"),
        (
            "shaders.properties",
            "shadowEntities=false\nshadowPlayer=true",
        ),
    ]);
    let run = |files: &Sources| plan(files, "minecraft:overworld", &BTreeMap::new()).unwrap();
    let first = run(&files);
    let uses = |plan: &Plan, name: &str| {
        let found = plan.features.iter().find(|f| f.uses.contains(&name));
        found.map(|f| f.pass.name.clone())
    };
    assert_eq!(uses(&first, "entity").unwrap(), "gbuffers_entities");
    assert_eq!(uses(&first, "entity_blended").unwrap(), "gbuffers_entities");
    assert_eq!(uses(&first, "weather").unwrap(), "gbuffers_textured");
    assert_eq!(uses(&first, "hand").unwrap(), "gbuffers_textured");
    assert_eq!(uses(&first, "glint"), None);
    // Entities, everything else, clouds and the hand.
    assert_eq!(first.features.len(), 4);
    assert_eq!(first.features[0].pass.blend, ["GAME"]);
    assert_eq!(first.casts, ["player", "translucent"]);
    assert!(first.caster.is_some());
    assert_eq!(first.entities.len(), 2);
    assert!(first.notes.is_empty(), "{:?}", first.notes);

    // A broken program leaves its features to the game.
    files.insert("gbuffers_entities.fsh".into(), "not a shader".into());
    let broken = run(&files);
    assert_eq!(uses(&broken, "entity"), None);
    assert!(uses(&broken, "particle").is_some());
    assert_eq!(broken.notes.len(), 1, "{:?}", broken.notes);
}

#[test]
fn drops_only_unread_transient_outputs() {
    let mut files = sources(&[
        (
            "composite.fsh",
            "/* RENDERTARGETS: 6 */ void main(){gl_FragColor=vec4(1.0);}",
        ),
        ("final.fsh", COLOR),
    ]);
    let world = "minecraft:overworld";
    assert_eq!(names(&files, world, &[]), ["final"]);
    files.insert("final.fsh".into(), COLOR.replace("colortex0", "colortex6"));
    assert_eq!(names(&files, world, &[]), ["composite", "final"]);
}

#[test]
fn selects_special_programs_before_geometry_fallbacks() {
    let vertex = "void main(){ gl_Position = ftransform(); }";
    let mut files = sources(&[("final.fsh", COLOR)]);
    let programs = [
        ("destroy", "gbuffers_damagedblock", "gbuffers_terrain"),
        ("beacon", "gbuffers_beaconbeam", "gbuffers_textured"),
        ("lightning", "gbuffers_lightning", "gbuffers_basic"),
    ];
    for dedicated in [false, true] {
        for (_, stem, fallback) in programs {
            let program = if dedicated { stem } else { fallback };
            files.insert(format!("{program}.vsh"), vertex.into());
            let fragment = "void main(){ gl_FragColor = vec4(1.0); }";
            files.insert(format!("{program}.fsh"), fragment.into());
        }
        let plan = plan(&files, "minecraft:overworld", &BTreeMap::new()).unwrap();
        for (name, stem, fallback) in programs {
            let feature = plan
                .features
                .iter()
                .find(|f| f.uses.contains(&name))
                .unwrap_or_else(|| panic!("Missing {name}: {:?}", plan.notes));
            assert_eq!(feature.pass.name, if dedicated { stem } else { fallback });
        }
    }
}

#[test]
fn plans_the_sky_as_a_whole() {
    let vertex = "varying vec4 c; void main(){ gl_Position = ftransform(); c = gl_Color; }";
    let code = "varying vec4 c; uniform int renderStage; void main(){ if (renderStage == MC_RENDER_STAGE_STARS) discard; gl_FragData[0] = c; }";
    let mut files = sources(&[
        ("final.fsh", COLOR),
        ("gbuffers_skybasic.vsh", vertex),
        ("gbuffers_skybasic.fsh", code),
        ("gbuffers_skytextured.vsh", vertex),
        ("gbuffers_skytextured.fsh", code),
        (
            "shaders.properties",
            "sun=false\nblend.gbuffers_skytextured=off",
        ),
    ]);
    let run = |files: &Sources, dimension: &str| plan(files, dimension, &BTreeMap::new()).unwrap();
    let world = "minecraft:overworld";
    let first = run(&files, world);
    assert_eq!(first.sky_basic.unwrap().blend, ["GAME"]);
    assert_eq!(first.sky_textured.unwrap().blend, [""]);
    assert_eq!(first.hidden, ["sun"]);
    assert!(first.notes.is_empty(), "{:?}", first.notes);

    // Half a sky stays with the game, except in the End.
    files.remove("gbuffers_skybasic.fsh");
    let half = run(&files, world);
    assert!(half.sky_basic.is_none() && half.sky_textured.is_none());
    assert_eq!(
        half.notes,
        ["programs without geometry: gbuffers_skytextured"]
    );
    assert!(run(&files, "minecraft:the_end").sky_textured.is_some());

    files.insert("gbuffers_basic.vsh".into(), vertex.into());
    files.insert("gbuffers_basic.fsh".into(), code.into());
    assert_eq!(run(&files, world).sky_basic.unwrap().name, "gbuffers_basic");
}

#[test]
fn hides_clouds_only_when_the_pack_does() {
    let program = "#define CLOUDS 2 //[2 3]\nvoid main(){\n#if CLOUDS != 3\ndiscard;\n#endif\ngl_FragColor = vec4(1.0); }";
    let files = sources(&[("final.fsh", COLOR), ("gbuffers_clouds.fsh", program)]);
    let run = |files: &Sources, settings: &[(&str, &str)]| {
        let world = "minecraft:overworld";
        plan(files, world, &settings.iter().copied().collect()).unwrap()
    };
    let own = run(&files, &[]);
    assert_eq!(own.hidden, ["clouds"]);
    assert!(own.notes.is_empty());
    let game = run(&files, &[("CLOUDS", "3")]);
    assert!(game.hidden.is_empty() && game.notes.is_empty());
    assert_eq!(game.features[0].pass.name, "gbuffers_clouds");
    let off = sources(&[("final.fsh", COLOR), ("shaders.properties", "clouds=off")]);
    assert_eq!(run(&off, &[]).hidden, ["clouds"]);
}

#[test]
fn image_kernels_are_bounded_and_ordered() {
    let kernel = "layout(local_size_x=8,local_size_y=8) in;
    const vec2 workGroupsRender = vec2(1.0);
    layout(rgba8) uniform writeonly image2D colorimg0;
    void main(){imageStore(colorimg0,ivec2(gl_GlobalInvocationID.xy),vec4(1.0));}";
    let mut files = sources(&[
        ("composite.csh", kernel),
        ("composite.fsh", COLOR),
        ("final.fsh", COLOR),
    ]);
    let world = "minecraft:overworld";
    assert_eq!(
        names(&files, world, &[]),
        ["composite.csh", "composite", "final"]
    );
    for bad in [
        kernel.replace("colorimg0", "colorimg40"),
        kernel.replace("=8", "=9999"),
        kernel.replace("1.0", "999.0"),
    ] {
        files.insert("composite.csh".into(), bad);
        assert!(plan(&files, world, &BTreeMap::new()).is_err());
    }
}

#[test]
fn compute_programs_keep_their_order_settings_and_raw_volumes() {
    let kernel = |body: &str| {
        format!(
            "const int colortex1Format = RGBA16F;
            const bool colortex1Clear = false;
            const bool colortex0MipmapEnabled = true;
            layout(local_size_x=8,local_size_y=8) in;
            const vec2 workGroupsRender = vec2(0.5);
            layout(rgba16f) uniform image2D colorimg1;
            uniform sampler2D colortex0;
            {body}"
        )
    };
    let store = kernel(
        "uniform sampler3D colortex5; void main(){
        imageStore(colorimg1,ivec2(gl_GlobalInvocationID.yx),
            texture(colortex5,vec3(0.5))+texture2D(colortex0,vec2(0.5))); }",
    );
    let mut files = sources(&[
        ("composite_b.csh", &store),
        ("composite.csh", &store),
        ("composite_a.csh", &store),
        ("setup.csh", &store),
        ("shadowcomp.csh", &store),
        ("prepare.csh", &store),
        ("deferred1.csh", &store),
        ("composite.fsh", COLOR),
        ("final.fsh", COLOR),
        (
            "shaders.properties",
            "texture.composite.colortex5 = ramp.dat TEXTURE_3D R8 2 2 2 RED UNSIGNED_BYTE",
        ),
    ]);
    let world = "minecraft:overworld";
    // Only composite programs have the volume.
    assert!(plan(&files, world, &BTreeMap::new()).is_err());
    for name in ["setup", "shadowcomp", "prepare", "deferred1"] {
        files.insert(
            format!("{name}.csh"),
            kernel("void main(){ imageStore(colorimg1,ivec2(0),vec4(1.0)); }"),
        );
    }
    let made = plan(&files, world, &BTreeMap::new()).unwrap();
    let order: Vec<_> = made.passes.iter().map(|p| p.name.as_str()).collect();
    assert_eq!(
        order,
        [
            "setup.csh",
            "shadowcomp.csh",
            "prepare.csh",
            "deferred1.csh",
            "composite.csh",
            "composite_a.csh",
            "composite_b.csh",
            "composite",
            "final"
        ]
    );
    assert_eq!(made.passes[4].mipmaps, [0]);
    assert!(made.passes[4].flips.is_empty());
    assert!(
        made.passes[4]
            .fragment
            .contains("uniform sampler3D colortex5")
    );
    assert_eq!(made.buffers[&1].format, "RGBA16_FLOAT");
    assert!(!made.buffers[&1].clear);
}

#[test]
fn keeps_passes_that_only_compute_programs_read() {
    let mut files = sources(&[
        (
            "composite.fsh",
            "/* DRAWBUFFERS:4 */ void main(){ gl_FragData[0] = vec4(1.0); }",
        ),
        ("final.fsh", COLOR),
    ]);
    let world = "minecraft:overworld";
    assert_eq!(names(&files, world, &[]), ["final"]);
    let load = "layout(local_size_x=1) in;
        const ivec3 workGroups = ivec3(1);
        layout(rgba8) uniform image2D colorimg0;
        layout(rgba8) uniform readonly image2D colorimg4;
        void main(){ imageStore(colorimg0,ivec2(0),imageLoad(colorimg4,ivec2(0))); }";
    files.insert("composite1.csh".into(), load.into());
    assert_eq!(
        names(&files, world, &[]),
        ["composite", "composite1.csh", "final"]
    );
}

#[test]
fn follows_pack_menu_links_without_empty_cycles() {
    let files = sources(&[(
        "shaders.properties",
        "screen=<profile> [A] [LOOP] [MISSING] *\nscreen.A=FOG <empty> \\\n SKY\nscreen.LOOP=[LOOP]\nscreen.A.columns=2",
    )]);
    let rows = screens(
        &files,
        &[
            "PROFILE none none".into(),
            "FOG true true false".into(),
            "SKY 1 0 1".into(),
        ],
    );
    assert_eq!(rows, ["@ PROFILE [A] *", "@A FOG <empty> SKY"]);
}

#[test]
fn reads_buffer_sizes() {
    assert_eq!(buffer_size("0.5 1.0"), Some(([0, 0], [0.5, 1.0])));
    assert_eq!(buffer_size("192 108"), Some(([192, 108], [1.0, 1.0])));
    for bad in [
        "", "192", "0 8", "9000 8", "0.0 1.0", "3.0 1.0", "NaN. 1.0", "-1 5",
    ] {
        assert_eq!(buffer_size(bad), None, "{bad}");
    }
}

#[test]
fn preserves_fragment_storage_passes_without_color_outputs() {
    let mut files = sources(&[
        (
            "prepare.fsh",
            "layout(r32ui) uniform uimage2D colorimg9; void main(){imageAtomicMin(colorimg9,ivec2(0),1u);}",
        ),
        ("final.fsh", "void main(){gl_FragColor=vec4(1.0);}"),
    ]);
    let planned = plan(&files, "minecraft:overworld", &BTreeMap::new()).unwrap();
    assert_eq!(planned.buffers[&9].format, "R32_UINT");
    assert_eq!(planned.passes[0].name, "prepare");
    assert!(planned.passes[0].targets.is_empty() && planned.passes[0].flips.is_empty());
    files.insert("prepare1.fsh".into(),"layout(rgba8) uniform image2D colorimg9; void main(){imageStore(colorimg9,ivec2(0),vec4(0));}".into());
    assert!(plan(&files, "minecraft:overworld", &BTreeMap::new()).is_err());
}

#[test]
fn links_triangle_shadows_and_shares_storage() {
    let shader="layout(triangles) in; layout(triangle_strip,max_vertices=6) out;
        in vec2 uv[3]; out vec2 coord; layout(std430,binding=0) buffer Data { uint count; };
        void main(){atomicAdd(count,1u);for(int i=0;i<3;i++){coord=uv[i]; gl_Position=gl_in[i].gl_Position;EmitVertex();}EndPrimitive();}";
    let mut files = sources(&[
        ("shaders.properties", "bufferObject.0=64"),
        (
            "shadow.vsh",
            "out vec2 uv; void main(){uv=gl_MultiTexCoord0.xy;gl_Position=ftransform();}",
        ),
        ("shadow.gsh", shader),
        (
            "shadow.fsh",
            "in vec2 coord; void main(){gl_FragColor=vec4(coord,0,1);}",
        ),
        (
            "final.fsh",
            "uniform sampler2D shadowtex0; void main(){gl_FragColor=texture2D(shadowtex0,vec2(0));}",
        ),
    ]);
    let build = |files: &Sources| plan(files, "minecraft:overworld", &BTreeMap::new());
    let pass = build(&files).unwrap().shadow.unwrap().pass;
    assert_eq!(pass.storage, [(0, 64)]);
    assert!(pass.geometry.contains("in vec2 uv[3]"));
    assert!(pass.geometry.contains("binding=48"));
    assert!(pass.geometry.contains("gl_Position.z + gl_Position.w"));
    assert!(!pass.vertex.contains("gl_Position.z + gl_Position.w"));
    for (from, to) in [
        ("triangles", "points"),
        ("=6", "=99"),
        ("vec2 uv", "vec3 uv"),
        ("binding=0", "binding=1"),
    ] {
        files.insert("shadow.gsh".into(), shader.replace(from, to));
        assert!(build(&files).is_err(), "{to}");
    }
}

#[test]
fn plans_shadows_that_only_fill_an_image() {
    let read =
        "uniform sampler3D light; void main(){ gl_FragColor = texelFetch(light, ivec3(0), 0); }";
    let mut files = sources(&[
        (
            "shaders.properties",
            "image.voxels = light rgba rgba8 unsigned_byte true false 8 8 8",
        ),
        (
            "shadow.vsh",
            "writeonly uniform image3D voxels; void main(){ gl_Position = ftransform(); imageStore(voxels, ivec3(0), gl_Color); }",
        ),
        ("shadow.fsh", "void main(){ gl_FragData[0] = vec4(1.0); }"),
        ("final.fsh", read),
    ]);
    let planned = plan(&files, "minecraft:overworld", &BTreeMap::new()).unwrap();
    assert_eq!(planned.images.len(), 1);
    assert_eq!(
        planned.shadow.unwrap().pass.images,
        [("image.voxels".into(), 40)]
    );
    files.insert(
        "final.fsh".into(),
        "void main(){ gl_FragColor = vec4(1.0); }".into(),
    );
    let unread = plan(&files, "minecraft:overworld", &BTreeMap::new()).unwrap();
    assert!(unread.shadow.is_none() && unread.images.is_empty());
}

#[test]
fn integer_images_stay_inside_compute_programs() {
    let kernel = "layout(local_size_x=1) in;
        const ivec3 workGroups = ivec3(1);
        layout(r32ui) uniform uimage2D colorimg3;
        void main(){ imageAtomicAdd(colorimg3,ivec2(0),1u); }";
    let mut files = sources(&[("composite.csh", kernel), ("final.fsh", COLOR)]);
    let world = "minecraft:overworld";
    let made = plan(&files, world, &BTreeMap::new()).unwrap();
    assert_eq!(made.buffers[&3].format, "R32_UINT");
    files.insert("final.fsh".into(), COLOR.replace("colortex0", "colortex3"));
    assert!(plan(&files, world, &BTreeMap::new()).is_err());
    files.insert("final.fsh".into(), COLOR.into());
    files.insert(
        "composite.csh".into(),
        kernel.replace("colorimg3", "colorimg0"),
    );
    assert!(plan(&files, world, &BTreeMap::new()).is_err());
}

#[test]
fn refuses_what_it_cannot_run() {
    for files in [
        sources(&[("final.fsh", COLOR), ("composite.csh", "")]),
        sources(&[("readme.glsl", "")]),
        sources(&[("gbuffers_water.fsh", COLOR)]),
        sources(&[(
            "final.fsh",
            "uniform sampler3D lut; void main(){ gl_FragColor = texture3D(lut, vec3(0.0)); }",
        )]),
    ] {
        assert!(plan(&files, "minecraft:overworld", &BTreeMap::new()).is_err());
    }
}

#[test]
fn a_profile_that_includes_itself_many_times_stays_cheap() {
    let own = format!("profile.A = {}!BLOOM", "profile.A ".repeat(200));
    let files = sources(&[
        ("final.fsh", COLOR),
        ("composite.fsh", COLOR),
        ("lib/s.glsl", "#define BLOOM\n#ifdef BLOOM\n#endif"),
        (
            "shaders.properties",
            &format!("program.composite.enabled = BLOOM\n{own}"),
        ),
    ]);
    let start = std::time::Instant::now();
    names(&files, "minecraft:overworld", &[("PROFILE", "A")]);
    assert!(start.elapsed().as_secs() < 5);
}

#[test]
fn a_repeated_texture_property_replaces_the_earlier_one() {
    let texture = "texture.composite.colortex5 = first.png\ntexture.composite.gaux2 = second.png";
    let files = sources(&[
        ("composite.fsh", &COLOR.replace("colortex0", "colortex5")),
        ("shaders.properties", texture),
    ]);
    let plan = plan(&files, "minecraft:overworld", &BTreeMap::new()).unwrap();
    let paths: Vec<_> = plan.textures.iter().map(|t| t.path.as_str()).collect();
    assert_eq!(paths, ["second.png"]);
}

#[test]
fn a_shadow_map_keeps_outputs_up_to_the_first_repeated_image() {
    let files = sources(&[
        (
            "final.fsh",
            "varying vec2 texcoord; uniform sampler2D shadowcolor0; void main(){ gl_FragColor = texture2D(shadowcolor0, texcoord); }",
        ),
        ("shadow.vsh", "void main(){ gl_Position = ftransform(); }"),
        (
            "shadow.fsh",
            "/* DRAWBUFFERS:010 */ void main(){ gl_FragData[0] = vec4(1); gl_FragData[1] = vec4(1); gl_FragData[2] = vec4(1); }",
        ),
    ]);
    let plan = plan(&files, "minecraft:overworld", &BTreeMap::new()).unwrap();
    assert_eq!(plan.shadow.unwrap().pass.targets, [0, 1]);
}
