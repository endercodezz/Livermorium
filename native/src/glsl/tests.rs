use super::*;
use crate::images::Scope;
use crate::uniforms::Layout;

#[test]
fn links_legacy_stages() {
    let mut layout = Layout::default();
    let linked = link(
        "varying vec2 uv, unused; uniform mat4 gbufferModelView; attribute vec4 mc_Entity; void main(){ gl_Position = ftransform(); uv = gl_MultiTexCoord0.xy; }",
        "varying vec2 uv; uniform sampler2D gcolor, colortex0; uniform sampler2DShadow shadowtex0; uniform float viewWidth, sky; float pw = 1.0 / viewWidth;
         void main(){ gl_FragData[0] = sky * texture2D(gcolor, uv) * texture2D(colortex0, uv) * shadow2D(shadowtex0, vec3(uv, 1.0)).x; gl_FragData[1] = vec4(texture(shadowtex0, vec3(uv, pw))); }",
        Kind::Fullscreen,
        Geometry::default(),
        &mut layout,
        &Scope::default(),
    )
    .unwrap();
    assert_eq!(linked.outputs, 2);
    assert_eq!(
        linked.samplers,
        [("colortex0".into(), 3), ("shadowtex0".into(), 4)]
    );
    assert!(linked.fragment.contains("#define colortex0 gcolor"));
    assert!(linked.fragment.contains("lvShadow2D ( shadowtex0"));
    assert!(linked.fragment.contains("lvShadowTexture ( shadowtex0"));
    assert!(linked.vertex.contains("layout(location=0)  out vec2 uv"));
    assert!(linked.vertex.contains("\nvec2 unused ;"));
    assert_eq!(layout.missing().collect::<Vec<_>>(), ["sky"]);
}

#[test]
fn links_terrain_stages() {
    let vertex = "attribute vec4 mc_Entity; varying vec2 lm; flat out int id; void main(){ gl_Position = ftransform(); lm = (gl_TextureMatrix[1] * gl_MultiTexCoord1).xy; id = int(mc_Entity.x); }";
    let fragment = "varying vec2 lm; flat in int id; uniform sampler2D lightmap; void main(){ gl_FragData[0] = texture2D(lightmap, lm) * gl_FragCoord.z * float(id); }";
    let build = |kind, geometry| {
        link(
            vertex,
            fragment,
            kind,
            geometry,
            &mut Layout::default(),
            &Scope::default(),
        )
        .unwrap()
    };
    let terrain = build(Kind::Terrain, Geometry::default());
    assert!(
        terrain
            .vertex
            .contains("#define lvProjection gbufferProjection")
    );
    assert!(terrain.vertex.contains("gl_Position.z = lvDepthTerms.y"));
    assert!(terrain.fragment.contains("if (lvOut0.a <= 0.1) discard;"));
    assert!(terrain.fragment.contains("#define lvFragCoord vec4("));
    assert!(
        terrain
            .vertex
            .contains("layout(location=1) in float lvSectionVisibility")
    );
    assert!(
        terrain
            .vertex
            .contains("layout(location=2) out float lvVisibility")
    );
    assert!(
        terrain
            .fragment
            .contains("layout(location=2) in float lvVisibility")
    );
    assert!(!terrain.fragment.contains("LvDraw"));
    let layered = Geometry {
        alpha_test: None,
        ..Default::default()
    };
    let layered = build(Kind::Terrain, layered).fragment;
    assert!(layered.contains("uniform LvDraw"));
    assert!(layered.contains("lvOut0.a <= lvDraw.offset.w) discard;"));
    let water = Geometry {
        alpha_test: Some(-1.0),
        separate_ao: true,
        ..Default::default()
    };
    let water = build(Kind::Water, water);
    assert!(water.vertex.contains("#define LV_SEPARATE_AO"));
    assert!(!water.fragment.contains("lvOut0.a"));
    assert!(water.fragment.contains("lvVisibility < 1.0"));
    assert_eq!(water.samplers[1], ("watermask".into(), 4));
    let shadow = build(Kind::Shadow, Geometry::default());
    assert!(
        shadow
            .vertex
            .contains("#define lvProjection shadowProjection")
    );
    assert!(shadow.fragment.contains("#define lvFragCoord gl_FragCoord"));
    assert!(!shadow.vertex.contains("lvSectionVisibility"));
    assert!(!shadow.fragment.contains("lvVisibility"));
}

#[test]
fn links_features_with_ids_per_vertex() {
    let vertex = "uniform int currentRenderedItemId; uniform int entityId; attribute vec4 at_tangent; varying vec4 c; void main(){ gl_Position = ftransform(); c = gl_Color * float(entityId + currentRenderedItemId) + at_tangent; }";
    let fragment = "uniform int currentRenderedItemId; uniform int blockEntityId; uniform vec4 entityColor; uniform sampler2D tex; varying vec4 c; void main(){ vec4 a = texture2D(tex, c.xy); a.rgb = mix(a.rgb, entityColor.rgb, entityColor.a); gl_FragData[0] = blockEntityId + currentRenderedItemId == 7 ? c : a * gl_FragCoord.z; }";
    let build = |kind| {
        let mut layout = Layout::default();
        let linked = link(
            vertex,
            fragment,
            kind,
            Geometry::default(),
            &mut layout,
            &Scope::default(),
        )
        .unwrap();
        assert_eq!(layout.missing().count(), 0);
        linked
    };
    let entity = build(Kind::Feature);
    assert!(entity.vertex.contains("int entityId = int(lvFindIds().x);"));
    assert!(
        entity
            .vertex
            .contains("int currentRenderedItemId = int(lvFindIds().z);")
    );
    assert!(
        entity
            .fragment
            .contains("int currentRenderedItemId = int(lvIds.z);")
    );
    assert!(entity.vertex.contains("lvIds = lvFindIds();"));
    assert!(entity.fragment.contains("flat in ivec4 lvIds;"));
    assert!(
        entity
            .fragment
            .contains("int blockEntityId = int(lvIds.y);")
    );
    assert!(
        entity
            .fragment
            .contains("vec4 entityColor = vec4(lvEntityColor);")
    );
    assert!(entity.vertex.contains("(lvBobbing * lvGameView)"));
    assert!(!entity.vertex.contains("lvSectionVisibility"));
    let hand = build(Kind::Hand);
    assert!(hand.vertex.contains("lvProjection lvHandProjection"));
    assert!(hand.fragment.contains("gl_FragCoord.z + lvDepthTerms.x"));
    let caster = build(Kind::Caster);
    assert!(caster.vertex.contains("lvModelView shadowModelView"));
    // Blocks have no entity.
    let terrain = build(Kind::Terrain);
    assert!(terrain.vertex.contains("int entityId = int(0);"));
    assert!(!terrain.fragment.contains("lvIds"));
}

#[test]
fn links_sky_with_values_per_draw() {
    let vertex = "uniform int renderStage; varying vec4 c; void main(){ gl_Position = ftransform(); c = renderStage == 6 ? vec4(0.0) : gl_Color; }";
    let fragment = "uniform int renderStage; uniform sampler2D tex; varying vec4 c; void main(){ gl_FragColor = renderStage == 4 ? texture2D(tex, c.xy) : c; }";
    let mut layout = Layout::default();
    let shape = Geometry {
        alpha_test: Some(-1.0),
        ..Geometry::default()
    };
    let sky = link(
        vertex,
        fragment,
        Kind::Sky,
        shape,
        &mut layout,
        &Scope::default(),
    )
    .unwrap();
    for stage in [&sky.vertex, &sky.fragment] {
        assert!(stage.contains("uniform LvSky"));
        assert!(!stage.contains("int renderStage;"));
    }
    assert!(sky.vertex.contains("gl_Position.z = 0.0;"));
    assert!(!sky.vertex.contains("lvSectionVisibility"));
    assert!(!sky.fragment.contains("discard"));
    assert_eq!(sky.samplers, [("atlas".into(), 3)]);
    assert_eq!(layout.missing().count(), 0);
}

#[test]
fn packs_structures_and_flat_values_that_need_fewer_slots() {
    let values: String = (0..20).map(|i| format!("flat FLOW float a{i};")).collect();
    let outputs = format!(
        "struct Fog {{ vec3 color; float far; vec3 light; }}; flat FLOW Fog fog; {values} varying vec4 c;"
    );
    let vertex = format!(
        "{outputs} void main(){{ gl_Position = ftransform(); fog.color = gl_Color.rgb; fog.far = 1.0; fog.light = vec3(1.0); a3 = 2.0; c = gl_Color; }}"
    );
    let fragment = format!(
        "{outputs} void main(){{ gl_FragColor = vec4(fog.color * fog.far + fog.light, a3) * c; }}"
    );
    let linked = link(
        &vertex.replace("FLOW", "out"),
        &fragment.replace("FLOW", "in"),
        Kind::Fullscreen,
        Geometry::default(),
        &mut Layout::default(),
        &Scope::default(),
    )
    .unwrap();
    // Seven components and twenty values fill seven slots.
    assert!(
        linked.vertex.contains("flat out vec4 lvPack[7];"),
        "{}",
        linked.vertex
    );
    assert!(linked.fragment.contains("flat in vec4 lvPack[7];"));
    assert!(linked.fragment.contains("Fog fog;"));
}

#[test]
fn terrain_stages_write_declared_images() {
    let declared = [(
        "image.voxels".to_owned(),
        "voxel_sampler red_integer r8ui unsigned_byte true false 8 8 8".to_owned(),
    )];
    let images = crate::images::Images::parse(&declared, &Default::default()).unwrap();
    let vertex = "uniform int renderStage; writeonly uniform uimage3D voxels; void main(){ gl_Position = ftransform(); if (renderStage == 8) imageStore(voxels, ivec3(1), uvec4(2u)); }";
    let build = |scope: &Scope| {
        link(
            vertex,
            "void main(){ gl_FragColor = vec4(1.0); }",
            Kind::Shadow,
            Geometry::default(),
            &mut Layout::default(),
            scope,
        )
    };
    let shadow = build(&images.scope("shadow")).unwrap();
    assert_eq!(shadow.images, [("image.voxels".into(), 40)]);
    assert!(shadow.vertex.contains("#define renderStage lvDraw.block.w"));
    assert!(shadow.vertex.contains("binding=40"));
    assert!(!shadow.fragment.contains("voxels"));
    assert!(build(&Scope::default()).is_err());
}

#[test]
fn full_varyings_keep_terrain_without_fade() {
    let build = |count: usize| {
        let vertex = format!(
            "varying vec4 v[{count}]; void main(){{ gl_Position = ftransform(); v[0] = gl_Color; }}"
        );
        let fragment = format!("varying vec4 v[{count}]; void main(){{ gl_FragColor = v[0]; }}");
        link(
            &vertex,
            &fragment,
            Kind::Terrain,
            Geometry::default(),
            &mut Layout::default(),
            &Scope::default(),
        )
    };
    let spare = build(MAX_VARYINGS - 1).unwrap();
    assert!(spare.vertex.contains("lvSectionVisibility"));
    assert!(spare.fragment.contains("lvVisibility < 1.0"));
    let full = build(MAX_VARYINGS).unwrap();
    assert!(!full.vertex.contains("lvSectionVisibility"));
    assert!(!full.fragment.contains("lvVisibility"));
    assert!(build(MAX_VARYINGS + 1).is_err());
}

#[test]
fn rejects_unsupported_resources() {
    for source in [
        "layout(rgba8) uniform image2D x; void main(){ gl_FragColor = imageLoad(x, ivec2(0)); }",
        "uniform sampler3D x; void main(){ gl_FragColor = texture3D(x, vec3(0.0)); }",
        "buffer B { float x; }; void main(){ gl_FragColor = vec4(0.0); }",
        "varying vec2 missing; void main(){ gl_FragColor = vec4(0.0); }",
        "void main(){ lvOut0 = vec4(0.0); }",
        "void main(){ }",
        "void main(){ gl_FragColor = vec4(0.0);",
    ] {
        assert!(
            link(
                DEFAULT_VERTEX,
                source,
                Kind::Fullscreen,
                Geometry::default(),
                &mut Layout::default(),
                &Scope::default()
            )
            .is_err(),
            "{source}"
        );
    }
}
