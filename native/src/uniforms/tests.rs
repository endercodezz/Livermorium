use super::*;

fn client(values: &[(&str, f32)]) -> Vec<f32> {
    SCHEMA
        .iter()
        .flat_map(|(name, kind)| {
            let value = values.iter().find(|(n, _)| n == name).map_or(0.0, |v| v.1);
            vec![value; shape(kind).unwrap().0]
        })
        .collect()
}

#[test]
fn packs_hud_flag_as_bool_or_int() {
    for kind in ["bool", "int"] {
        let mut layout = Layout::default();
        layout.declare("hideGUI", kind).unwrap();
        for hidden in [0_i32, 1] {
            let block = layout
                .write(&client(&[("hideGUI", hidden as f32)]))
                .unwrap();
            assert_eq!(&block[..4], &hidden.to_le_bytes());
        }
    }
    assert!(Layout::default().declare("hideGUI", "float").is_err());
}

#[test]
fn custom_vectors_read_matrix_elements_and_other_vectors() {
    let mut notes = Vec::new();
    let mut layout = Layout::with_custom(
        [
            (
                "uniform.vec3.dir",
                "vec3(gbufferModelViewInverse.2.1, -viewWidth, equals(viewWidth, 2.05, 0.1))",
            ),
            ("uniform.vec2.pair", "vec2(dir.y, dir.z + 1)"),
            ("uniform.vec2.short", "vec2(1.0)"),
            ("uniform.vec3.copy", "dir"),
            ("uniform.float.bad", "gbufferModelViewInverse.4.0"),
        ]
        .into_iter(),
        &mut notes,
    );
    let refused = ["short", "copy", "bad"].map(|n| format!("custom uniform {n}"));
    assert_eq!(notes, refused);
    let at = [
        layout.declare("dir", "vec3").unwrap(),
        layout.declare("pair", "vec2").unwrap(),
    ];
    let mut values = client(&[("viewWidth", 2.0)]);
    let inverse = SCHEMA
        .iter()
        .take_while(|(name, _)| *name != "gbufferModelViewInverse")
        .map(|(_, kind)| shape(kind).unwrap().0)
        .sum::<usize>();
    // Column two, row one.
    values[inverse + 9] = 7.0;
    let block = layout.write(&values).unwrap();
    let read = |at: usize| f32::from_le_bytes(block[at..at + 4].try_into().unwrap());
    assert_eq!([0, 4, 8].map(|i| read(at[0] + i)), [7.0, -2.0, 1.0]);
    assert_eq!([0, 4].map(|i| read(at[1] + i)), [-2.0, 2.0]);
    let mut other = Layout::with_custom(
        [("uniform.vec2.pair", "vec2(1, 2)")].into_iter(),
        &mut notes,
    );
    other.declare("pair", "vec3").unwrap();
    assert_eq!(other.missing().collect::<Vec<_>>(), ["pair"]);
}

#[test]
fn packs_both_held_item_ids_as_signed_integers() {
    let mut layout = Layout::default();
    layout.declare("heldItemId", "int").unwrap();
    layout.declare("heldItemId2", "int").unwrap();
    let block = layout
        .write(&client(&[("heldItemId", 65535.0), ("heldItemId2", -1.0)]))
        .unwrap();
    assert_eq!(&block[..4], &65535_i32.to_le_bytes());
    assert_eq!(&block[4..8], &(-1_i32).to_le_bytes());
}

#[test]
fn packs_std140_and_custom_values() {
    let mut notes = Vec::new();
    let mut layout = Layout::with_custom(
        [
            ("variable.float.half", "sunAngle * 2.0"),
            (
                "uniform.float.fade",
                "clamp(1.0 - half, 0.0, if(half > 5, 0, 1))",
            ),
            (
                "uniform.bool.cold",
                "in(biome, BIOME_GROVE, BIOME_ICE_SPIKES)",
            ),
            ("uniform.vec3.bad", "1"),
        ]
        .into_iter(),
        &mut notes,
    );
    assert_eq!(notes, ["custom uniform bad"]);
    assert_eq!(layout.declare("frameCounter", "int").unwrap(), 0);
    assert_eq!(layout.declare("cameraPosition", "vec3").unwrap(), 16);
    assert_eq!(layout.declare("fade", "float").unwrap(), 28);
    assert_eq!(layout.declare("cold", "bool").unwrap(), 32);
    assert_eq!(layout.declare("unknown", "float").unwrap(), 36);
    assert_eq!(layout.missing().collect::<Vec<_>>(), ["unknown"]);
    assert!(layout.declare("cameraPosition", "vec2").is_err());
    let block = layout
        .write(&client(&[
            ("frameCounter", 7.0),
            ("sunAngle", 0.25),
            ("cameraPosition", 3.0),
            ("biome", biome("grove")),
        ]))
        .unwrap();
    let float = |at: usize| f32::from_le_bytes(block[at..at + 4].try_into().unwrap());
    assert_eq!(block[0], 7);
    assert_eq!(float(16), 3.0);
    assert_eq!(float(28), 0.5);
    assert_eq!(block[32], 1);
    assert!(layout.write(&[0.0]).is_err());
}

#[test]
fn camera_motion_is_available_to_shaders_and_expressions() {
    let mut layout = Layout::with_custom(
        [("uniform.float.motion", "relativeEyePosition.z + velocity")].into_iter(),
        &mut Vec::new(),
    );
    assert_eq!(layout.declare("relativeEyePosition", "vec3").unwrap(), 0);
    assert_eq!(layout.declare("velocity", "float").unwrap(), 12);
    assert_eq!(layout.declare("motion", "float").unwrap(), 16);
    assert!(layout.missing().next().is_none());
    let block = layout
        .write(&client(&[
            ("relativeEyePosition", -4.0),
            ("velocity", 0.25),
        ]))
        .unwrap();
    assert_eq!(&block[8..12], &(-4.0_f32).to_le_bytes());
    assert_eq!(&block[12..16], &0.25_f32.to_le_bytes());
    assert_eq!(&block[16..20], &(-3.75_f32).to_le_bytes());
}

#[test]
fn end_flash_packs_position_and_intensity_and_clears_on_exit() {
    let mut layout = Layout::default();
    assert_eq!(layout.declare("endFlashPosition", "vec3").unwrap(), 0);
    assert_eq!(layout.declare("endFlashIntensity", "float").unwrap(), 12);
    assert!(layout.missing().next().is_none());
    let block = layout
        .write(&client(&[
            ("endFlashPosition", 50.0),
            ("endFlashIntensity", 0.75),
        ]))
        .unwrap();
    assert_eq!(&block[8..12], &50.0_f32.to_le_bytes());
    assert_eq!(&block[12..16], &0.75_f32.to_le_bytes());
    assert_eq!(layout.write(&client(&[])).unwrap(), [0; 16]);
}

#[test]
fn smooth_uses_half_life() {
    let mut layout = Layout::with_custom(
        [("uniform.float.s", "smooth(1, rainStrength, 10, 10)")].into_iter(),
        &mut Vec::new(),
    );
    layout.declare("s", "float").unwrap();
    let mut sample = |rain: f32| {
        let block = layout
            .write(&client(&[("rainStrength", rain), ("frameTime", 1.0)]))
            .unwrap();
        f32::from_le_bytes(block[..4].try_into().unwrap())
    };
    assert_eq!(sample(0.0), 0.0);
    assert_eq!(sample(1.0), 0.5);
    assert_eq!(sample(1.0), 0.75);
}

#[test]
fn a_long_expression_is_refused_instead_of_overflowing_the_stack() {
    for link in ["+1", "*frameTime"] {
        let mut notes = Vec::new();
        let long = format!("1{}", link.repeat(200_000));
        let short = format!("1{}", link.repeat(500));
        let mut layout = Layout::with_custom(
            [
                ("uniform.float.long", long.as_str()),
                ("uniform.float.short", short.as_str()),
            ]
            .into_iter(),
            &mut notes,
        );
        assert_eq!(notes, ["custom uniform long"]);
        layout.declare("short", "float").unwrap();
        layout.write(&client(&[("frameTime", 1.0)])).unwrap();
    }
}
