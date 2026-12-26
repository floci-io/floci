{
  pkgs,
  version,
  hash,
  asset,
}:

let
  src = pkgs.fetchurl {
    url = "https://github.com/floci-io/floci/releases/download/${version}/${asset}";
    inherit hash;
  };
in
pkgs.stdenv.mkDerivation {
  pname = "floci-aws";
  inherit version src;

  dontUnpack = true;

  nativeBuildInputs = pkgs.lib.optionals pkgs.stdenv.hostPlatform.isLinux [
    pkgs.autoPatchelfHook
  ];

  buildInputs = pkgs.lib.optionals pkgs.stdenv.hostPlatform.isLinux [
    pkgs.stdenv.cc.cc.lib
  ];

  installPhase = ''
    install -Dm755 $src $out/bin/floci-aws
  '';

  meta = {
    description = "Local AWS emulator server";
    homepage = "https://github.com/floci-io/floci";
    license = pkgs.lib.licenses.mit;
    platforms = [
      "x86_64-linux"
      "aarch64-linux"
      "x86_64-darwin"
      "aarch64-darwin"
    ];
    mainProgram = "floci-aws";
  };
}
