use super::*;

fn process(source: &str) -> Result<Output> {
    run(
        &Sources::from([("final.fsh".into(), source.into())]),
        "final.fsh",
        &[],
        &BTreeMap::new(),
        Mode::Glsl,
    )
}

#[test]
fn conditions() {
    for (condition, expected) in [
        ("1 + 2 * 3 == 7", true),
        ("defined A && !defined(B)", true),
        ("A >= 2 || UNKNOWN", true),
        ("(A & 4) != 0", false),
        ("10 - 3 - 2 == 5", true),
        ("0.5 < 1.0", true),
        ("0x10 == 16", true),
    ] {
        let source = format!("#define A 3\n#if {condition}\nyes\n#else\nno\n#endif");
        assert_eq!(
            process(&source).unwrap().code.trim(),
            if expected { "yes" } else { "no" },
            "{condition}"
        );
    }
    assert!(process("#if 1 / 0\n#endif").is_err());
    assert!(process("#if 1").is_err());
}

#[test]
fn macros_expand_and_stop() {
    let code = process(
        "#define SQ(x) ((x)*(x))\n#define JOIN(a, b) a##b\n#define SELF SELF + 1\nSQ(SQ(y)) JOIN(tex, 1) SELF",
    )
    .unwrap()
    .code;
    assert_eq!(code.trim(), "((((y)*(y)))*(((y)*(y)))) tex1 SELF + 1");
    let code = process("#define F(a, b) a+b\nF(1,\n  F(2, 3)\n) end")
        .unwrap()
        .code;
    assert_eq!(code.trim(), "1+2+3 end");
    assert!(process("#define F(a) a\nF(1").is_err());
    let mut bomb = String::from("#define A0 x x x x x x x x\n");
    for i in 1..12 {
        let previous = format!("A{} ", i - 1).repeat(8);
        bomb.push_str(&format!("#define A{i} {previous}\n"));
    }
    bomb.push_str("A11");
    assert!(process(&bomb).unwrap_err().contains("budget"));
}

#[test]
fn inactive_includes_and_comments() {
    let output = process(
        "#ifdef MISSING\n#include \"/absent.glsl\"\n#endif\n/* DRAWBUFFERS:04 */\n/* a\n b */ x; // y",
    )
    .unwrap();
    assert_eq!(output.code.trim(), "x;");
    assert_eq!(output.targets, Some(vec![0, 4]));
    assert!(process("#include \"/final.fsh\"").is_err());
}

#[test]
fn properties_and_pipeline_constants() {
    let files = Sources::from([
        (
            "shaders.properties".into(),
            "# plain comment\n#ifdef AO\nprogram.deferred.enabled=AO\n#else\nx=1\n#endif\na=b \\\nc".into(),
        ),
        (
            "final.fsh".into(),
            "#define RES 1024\n/*\nconst int colortex0Format = RGBA16F; //main\n*/\nconst int shadowMapResolution = RES; // note".into(),
        ),
    ]);
    let none = BTreeMap::new();
    let run =
        |file: &str, macros: &[(&str, &str)], mode| run(&files, file, macros, &none, mode).unwrap();
    assert_eq!(
        run("shaders.properties", &[("AO", "")], Mode::Properties).code,
        "program.deferred.enabled=AO\na=b c\n"
    );
    assert_eq!(
        run("final.fsh", &[], Mode::Glsl).constants,
        [
            ("colortex0Format".into(), "RGBA16F".into()),
            ("shadowMapResolution".into(), "1024".into())
        ]
    );
}

#[test]
fn property_continuations_stop_before_directives() {
    let input = r"#if 1
block.1=stone \
 dirt \
 #endif
#if 0
block.2=grass \
#endif
block.3=sand";
    let files = Sources::from([("block.properties".into(), input.into())]);
    let out = run(
        &files,
        "block.properties",
        &[],
        &BTreeMap::new(),
        Mode::Properties,
    )
    .unwrap();
    assert_eq!(out.code, "block.1=stone  dirt \nblock.3=sand\n");
}

#[test]
fn settings_choose_only_listed_values() {
    let files = Sources::from([(
        "final.fsh".into(),
        "#define Q 1 //[1 2 3]\n//#define EXTRA\n#define BASE\nQ\n#ifdef EXTRA\nextra\n#endif\n#ifdef BASE\nbase\n#endif".into(),
    )]);
    let code = |pairs: &[(&'static str, &'static str)]| {
        run(
            &files,
            "final.fsh",
            &[],
            &pairs.iter().copied().collect(),
            Mode::Glsl,
        )
        .unwrap()
        .code
    };
    assert_eq!(code(&[]), "1\nbase\n");
    assert_eq!(code(&[("Q", "3"), ("EXTRA", "true")]), "3\nextra\nbase\n");
    assert_eq!(code(&[("Q", "9"), ("BASE", "false")]), "1\n");
}

#[test]
fn long_chains_are_refused_and_long_tables_are_not() {
    let check = |text: String| {
        let tokens: Vec<_> = tokenize(&text).into_iter().filter(|t| t != " ").collect();
        check_depth(&tokens)
    };
    for deep in [
        "+a".repeat(5000),
        "-".repeat(5000).replace('-', "- "),
        "(a".repeat(5000),
        "+f(a,b)".repeat(5000),
        "[0]".repeat(5000),
        ",a=1".repeat(5000),
        format!("+({})", ",a=1".repeat(5000)),
    ] {
        assert!(check(format!("a=a{deep};")).is_err());
    }
    assert!(check(format!("float t[]=float[](1.0{});", ",2.0".repeat(50_000))).is_ok());
    assert!(check(format!("float t[]={{1.0{}}};", ",2.0".repeat(4_000))).is_ok());
    assert!(check("a=a+a*(a+f(a,a)[2]);".repeat(50_000)).is_ok());
    assert!(check("for(int i=0;i<4;i++){a+=1;}".repeat(5_000)).is_ok());
}
