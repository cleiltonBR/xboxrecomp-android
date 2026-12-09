# XboxRecomp para Android — app de prova (Chaquopy)

Prova mínima dos passos 4–5 do projeto XboxRecomp para Android: um app Android
que embute o recompilador XboxRecomp (Python) via
[Chaquopy](https://chaquo.com/chaquopy/) 17.0.0 (Python 3.12) e prova que o
capstone carrega no aparelho.

O que a tela do app mostra ao abrir (`proof.check()`):

- versão do Python embutido;
- `capstone: 5.0.7` + uma desmontagem x86-32 de teste (prova que o
  `libcapstone.so` ARM64 carregou);
- `tools import ok: recomp, disasm, xbe_parser`.

## Como funciona o build

- O `libcapstone.so` **não** está no repositório (é binário). O workflow
  `.github/workflows/android-proof.yml` compila o capstone 5.0.7 do fonte
  oficial com o NDK 27.2.12479018 (`arm64-v8a`, só x86) e o coloca em
  `app/src/main/python/capstone/lib/` antes do `assembleDebug`.
- O código Python do recompilador (`app/src/main/python/tools/`) é uma cópia
  das ferramentas do [XboxRecomp](https://github.com/Sp00nzNet/xboxrecomp)
  v0.19.0. O `test.xbe` de conformância não está incluído (binário); o
  `proof.check()` não precisa dele.
- Build: JDK 17, Python 3.12, Android SDK 35, Gradle 8.9, AGP 8.7.2.
  O APK de prova sai como artefato `xboxrecomp-proof-debug` da run.

## Estado

- Passo 5: build da prova no GitHub Actions + teste no aparelho.
- Depois: ponte completa do pipeline (`xbe_parser` → `disasm` → `recomp` num
  XBE escolhido pelo usuário) + workflow de empacotamento
  "recebe C gerado → APK".
