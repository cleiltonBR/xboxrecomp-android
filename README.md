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

- Passo 5: build da prova no GitHub Actions + teste no aparelho (passou).
- Passo 6: o app virou a ferramenta — ponte completa do pipeline
  (`recomp_bridge.py`: `xbe_parser` → `disasm` → `recomp` num XBE
  escolhido pelo usuário via SAF, sem comando manual). A tela mostra o
  resumo (funções, falhas, linhas, SHA-256 do C) e oferece salvar o C
  gerado (SAF), partilhar (FileProvider) e "Enviar para empacotar"
  (sobe o C para `games/<slug>/` e dispara o workflow de empacotamento
  nas Actions; o token do GitHub fica guardado com criptografia).
  O botão "Executar prova" continua rodando o `proof.check()` do passo 5.
- Empacotamento: `packaging-workflow/android-package-game.yml` (ainda não
  no repositório — arquivo de workflow, criado via navegador) compila o
  runtime com o NDK, linka o C gerado em `libgame.so` e publica o
  artefato `game-<slug>-native`; desde a 7d-2 ele também monta o APK do
  jogo (`:player:assembleDebug`, artefato `game-<slug>-apk`). Os patches
  Android do runtime (passos 1–3) estão em
  `runtime-patches/android-0.19.0.patch`.
- Passo 7a: jogador genérico em `player/` (`GameActivity` + EGL + JNI
  que carrega a `libgame.so` por `dlopen`/`dlsym` e roda o bootstrap do
  runtime na ordem do `main.c` do desktop). O jogador não conhece o
  jogo: sem Title ID, sem paths, sem hooks. Detalhes e inventário
  de reaproveitamento do port MOH em `PASSO7-7A-RESULTADO.md`
  (fora do repositório, no workspace).
- Passo 7b: entrada do jogador — overlay de toque (`TouchControls`:
  stick virtual, arrastar para olhar, botão FIRE, A/B/X/Y, D-pad,
  shoulders, Start/Back) e gamepad físico (`GamepadInput`: KeyEvent/
  MotionEvent), convergindo num `PadState` e indo ao runtime por
  `nativeSetPadState` -> provedor `player_pad_*` no ramo ANDROID de
  `xinput_device.c` (patch). Detalhes em `PASSO7-7B-RESULTADO.md`
  (fora do repositório).
- Passo 7c: áudio end-to-end — error callback no `apu_aaudio.c`
  (patch) que reabre o stream AAudio quando ele desconecta (troca de
  dispositivo de áudio, fone), shutdown da APU no `shutdownRuntimeLocked`
  (antes do kernel e da memória; sem ele, o stream ficava aberto e um
  retry criava uma segunda instância da APU), e o estado do áudio no
  `nativeStatus()` (`audio=active played=N frames underruns=M`). Ainda
  sem APK do jogo (7d). O workflow `android-proof.yml` atual só compila
  `:app` — o `:player` só entra no CI quando o workflow for estendido
  (7d). Detalhes em `PASSO7-7C-RESULTADO.md` (fora do repositório).
- Passo 7d-1: runtime patch v2 — correções genéricas de boot portadas
  do port MOH (rounds 44/48: longjmp guard com cópia limpa de regs e
  recusa de buf lixo; round 5: guarda do `RtlLeaveCriticalSection`;
  round 34: emulação do load de -1 como 0 no JNI), heartbeat a cada 2 s
  e maps summary no boot, utilitário GOT-hook (`player_install_got_hook`,
  sem chamadores). Não portado: fallback do longjmp para slot vivo
  (rounds 50/53 — take nunca provado no aparelho), emulação typename
  (round 52 — específica do MOH), reentry de CS (rounds 6/7 — não se
  aplica ao 0.19.0), `RECOMP_XMM_BIN`/`RECOMP_REGS_CACHE`/
  `RECOMP_FLUSH_AHEAD`. Detalhes em `PASSO7-7D-1-RESULTADO.md`
  (fora do repositório).
- Passo 7d-2: APK do jogo — o workflow de empacotamento
  (`packaging-workflow/android-package-game.yml`, atualizado via
  navegador) agora também monta `:player:assembleDebug`: copia a
  `libgame.so` do slug para `player/src/main/jniLibs/arm64-v8a/` e
  escreve `player/src/main/assets/game.json` (slug, applicationId,
  build), com `applicationId` por jogo
  (`com.example.xboxrecompplayer.<slug-sanitizado>`, via
  `-PgameApplicationId`) e rótulo do launcher com o slug
  (`-PgameLabel`), assinado com a mesma keystore de debug fixa do tool
  app (`app/debug.keystore.b64`). O artefato nativo
  `game-<slug>-native` continua existindo; o APK sai como artefato
  `game-<slug>-apk`. O jogador carrega o jogo por
  `dlopen("libgame.so")` — não precisa do slug para carregar; o slug
  só aparece no status (lido do `game.json`). Detalhes em
  `PASSO7-7D-2-RESULTADO.md` (fora do repositório).
- Passo 7d-3: GameService em primeiro plano (modelo do port MOH, sem
  nada específico do MOH) — `GameService.java` com partial wake lock e
  notificação persistente (título com o slug do jogo, ação "Parar
  jogo"), iniciado no INICIAR JOGO e parado na saída; se não puder
  iniciar, o jogador continua só em foreground (fallback registrado
  em `player-runtime.log`). Permissões no manifest do jogador:
  `WAKE_LOCK`, `FOREGROUND_SERVICE`,
  `FOREGROUND_SERVICE_SPECIAL_USE`; serviço `specialUse` com o uso
  declarado. A surface loss / rotação / background não mata o jogo:
  o render thread já sobrevive pela surface destacável da 7a e o
  serviço mantém o processo vivo. Detalhes em
  `PASSO7-7D-3-RESULTADO.md` (fora do repositório).
