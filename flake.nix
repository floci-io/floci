{
  description = "Floci - Local AWS Emulator";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";

    nixpkgs-darwin.url = "github:NixOS/nixpkgs/nixpkgs-26.05-darwin";
  };

  outputs =
    {
      self,
      nixpkgs,
      nixpkgs-darwin,
    }:
    let
      version = "2.7.0";

      systems = [
        "x86_64-linux"
        "aarch64-linux"
        "aarch64-darwin"
        "x86_64-darwin"
      ];

      platforms = {
        x86_64-linux = {
          asset = "floci-aws-linux-amd64";
          hash = "sha256-zkF/aT0Dwo77TxIEjD5g1IwUgW1BPjaiRcbkRiTY7ME=";
        };

        aarch64-linux = {
          asset = "floci-aws-linux-arm64";
          hash = "sha256-N5x/n0DDG7Jnr4dHjYXK/2Wa4fp3/RUj6Ddju75al/o=";
        };

        aarch64-darwin = {
          asset = "floci-aws-darwin-arm64";
          hash = "sha256-kpQsrFVAhg9z51zzT7UZuwqGMDQl3dmRVE6dJMLT5Bg=";
        };

        x86_64-darwin = {
          asset = "floci-aws-darwin-amd64";
          hash = "sha256-8Sv4P2eLXX/t/cKWl6/4KOhafJuWjEzP7XvKRDAP53g=";
        };
      };

      mkFloci =
        system: asset: hash:
        let
          pkgsSource = if nixpkgs.lib.hasSuffix "-darwin" system then nixpkgs-darwin else nixpkgs;

          pkgs = import pkgsSource {
            inherit system;
          };
        in
        pkgs.callPackage ./default.nix {
          inherit version asset hash;
        };

    in
    {
      packages =
        nixpkgs.lib.genAttrs systems (system: {
          default = mkFloci system platforms.${system}.asset platforms.${system}.hash;
        })
        // {
          aarch64-linux = {
            default = mkFloci "aarch64-linux" platforms.aarch64-linux.asset platforms.aarch64-linux.hash;

            baseline =
              mkFloci "aarch64-linux" "floci-aws-linux-arm64-baseline"
                "sha256-BYRC0NCfguQG/kSu5sepA+gXkysqN+0A8JmyYahvUb4=";
          };
        };
    };
}
