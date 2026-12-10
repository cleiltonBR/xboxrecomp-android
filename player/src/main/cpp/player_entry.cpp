// player_entry.cpp -- JNI do jogador generico XboxRecomp (passo 7a).
//
// Carrega a libgame.so do jogo (runtime 0.19.0 + C gerado, linkados pelo
// workflow de empacotamento) com dlopen/dlsym e roda o bootstrap do
// runtime na ordem do main.c do desktop. NADA aqui e especifico de um
// jogo: sem Title ID, sem paths de jogo, sem hooks de enderecos.
//
// Decisao de arquitetura (ver PASSO7-7A-RESULTADO.md, secao 3): o JNI
// NAO linka com o runtime em tempo de compilacao. Todos os simbolos do
// runtime sao resolvidos em tempo de execucao por dlsym, porque a
// libgame.so ja os exporta como simbolos dinamicos (provado: nm -D no
// .so do passo 3 + o proprio workflow de empacotamento verifica
// `llvm-nm -D libgame.so | grep recomp_lookup|recomp_dispatch_init`).
// O mesmo jogador serve a qualquer jogo: so a libgame.so muda.
//
// O que o jogador NAO faz (fases seguintes): APK do jogo (7d),
// polling/download no tool app (7e). Sem SDL2, sem Vulkan. Entrada de
// toque/gamepad (7b) existe: PadState + TouchControls + GamepadInput em
// Java, nativeSetPadState aqui, provedor player_pad_* no ramo ANDROID de
// xinput_device.c. Audio end-to-end (7c) existe: error callback + restart
// do stream AAudio no runtime (patch v2), shutdown da APU no
// shutdownRuntimeLocked, e estado do audio no nativeStatus().
//
// Adaptado do native_entry.cpp do port MOH (branch android-port-playable,
// head bc64336): mesma ordem de bootstrap, mesmo padrao de surface
// destacavel, mesmo parse do cabecalho XBE, mesma ligacao da APU e
// mesmo handler de falta MMIO. O que ficou de fora de proposito:
// diagnosticos do MOH (heartbeat, PC sampler, heap audit), ganchos
// GOT/PLT de funcoes do jogo (enderecos do MOH), reparos de boot
// especificos (string-table Lua, 26E380, 26DDE0, 57D0, 1D0EA0) e o
// warm-up D3D via COM (o jogo cria o proprio device pelo thunk; o
// jogador so precisa do EGL + d3d8_android_set_egl_surface).
// O handler MMIO nao inclui a emulacao do read -1 (round 34 do MOH):
// ela precisa de mmio_decode_a64.h, que so existe com o fonte do
// runtime (workflow 7d) -- diferido para o patch v2 (ver relatorio).
// 7d-1: incluída — o header foi vendado em player/src/main/cpp/
// (mmio_decode_a64.h, byte a byte igual ao do 0.19.0, autocontido:
// só <stdint.h>/<ucontext.h>/<asm/sigcontext.h>) e o handler emula
// o load de -1 como 0 antes de xbox_PosixMmioFault. O heartbeat
// (7d-1) e o maps summary vivem aqui; o GOT-hook utilitário
// (player_install_got_hook) também, sem chamadores nesta fase.

#include <jni.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <EGL/egl.h>
#include <GLES3/gl3.h>

#include <atomic>
#include <chrono>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <fstream>
#include <mutex>
#include <string>
#include <thread>
#include <unistd.h>
#include <vector>
#include <sys/mman.h>
#include <sys/stat.h>

// 7d-1: decoder A64 do runtime, vendado (ver mmio_decode_a64.h).
// Só é ativo em __aarch64__; nas outras arquiteturas o header é vazio.
#include "mmio_decode_a64.h"

// ---------------------------------------------------------------------------
// Log
// ---------------------------------------------------------------------------
// O jogador escreve em <filesDir>/player-runtime.log e redireciona o
// stderr do processo para o mesmo arquivo: os fprintf do runtime (que
// vao para stderr) chegam ao log que o usuario partilha, sem depender
// de um simbolo de log no runtime.

static char g_log_path[1024] = {0};

static void appendPlayerLog(const char* message) {
    if (!g_log_path[0] || !message) return;
    int fd = open(g_log_path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (fd < 0) return;
    (void)write(fd, message, strlen(message));
    (void)write(fd, "\n", 1);
    close(fd);
}

static std::chrono::steady_clock::time_point g_boot_start =
    std::chrono::steady_clock::now();

static long long bootElapsedMs() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - g_boot_start).count();
}

static void logStep(const char* mark, const char* step) {
    char line[256];
    const long long ms = bootElapsedMs();
    snprintf(line, sizeof(line), "[+%lld.%03llds] %s %s",
             ms / 1000, ms % 1000, mark, step);
    appendPlayerLog(line);
}

// ---------------------------------------------------------------------------
// Estado
// ---------------------------------------------------------------------------
static std::atomic<bool> g_running{false};
static std::thread g_thread;
static std::atomic<int> g_stage{0};
static std::atomic<int> g_error{0};
static std::atomic<unsigned long long> g_frames{0};
static std::atomic<bool> g_start_requested{false};
static std::mutex g_game_dir_mutex;
static std::mutex g_surface_mutex;
static ANativeWindow* g_pending_window = nullptr;  // guarded by g_surface_mutex
static bool g_detach_requested = false;            // guarded by g_surface_mutex
static std::string g_game_dir;
static uint32_t g_xbe_entry = 0;
static uint32_t g_xbe_kernel_thunk = 0;
static std::string g_xbe_validation = "XBE not inspected";
static std::vector<uint8_t> g_xbe_image;
static std::atomic<int> g_runtime_stage{0};
static std::string g_runtime_status = "waiting for a valid XBE";
static bool g_memory_started = false;
static bool g_kernel_started = false;
static bool g_libgame_loaded = false;
// Surface EGL corrente, para entregar ao runtime logo apos o dlopen
// (a entrega em attachSurface so funciona quando set_egl_surface ja
// foi resolvido; no primeiro boot a libgame ainda nao foi carregada).
static EGLDisplay g_egl_display = EGL_NO_DISPLAY;
static EGLSurface g_egl_surface = EGL_NO_SURFACE;
static int g_egl_width = 0;
static int g_egl_height = 0;

// Snapshots sem lock para nativeStatus() (o render thread segura
// g_game_dir_mutex durante entry(), como no MOH).
static uint32_t g_xbe_entry_cached = 0;
static uint32_t g_xbe_thunk_cached = 0;
static size_t g_xbe_bytes_cached = 0;
static char g_xbe_validation_cached[64] = "XBE not inspected";

// ---------------------------------------------------------------------------
// Runtime: simbolos resolvidos por dlsym em libgame.so
// ---------------------------------------------------------------------------
// Tipos minimos, sem os headers do runtime: o jogador compila sem o
// fonte do runtime (que so existe no workflow de empacotamento / 7d).
// Cada ponteiro e checado no carregamento; um simbolo ausente aborta
// o boot com status legivel, nunca com crash.

typedef int (*memory_layout_init_fn)(const void* xbe_data, size_t xbe_size);
typedef void (*void_fn)(void);
typedef void* (*memory_base_fn)(void);
typedef long (*memory_offset_fn)(void);  // ptrdiff_t
typedef size_t (*mapped_size_fn)(void);
typedef void* (*apu_init_fn)(uint8_t* ram_ptr);
typedef void (*ohci_init_fn)(void);
typedef void (*input_init_fn)(void);
typedef void (*kernel_init_fn)(void);
typedef void (*path_init_fn)(const char* game_dir, const char* save_dir);
typedef void (*thunk_address_fn)(uint32_t* xbox_va, uint32_t* count);
typedef void (*kernel_bridge_init_fn)(void);
typedef void (*entry_fn)(void);
typedef entry_fn (*recomp_lookup_fn)(uint32_t xbox_va);
typedef int (*dispatch_init_fn)(void);
typedef int (*posix_mmio_fault_fn)(void* ucontext, uintptr_t fault_addr);
typedef void (*set_egl_surface_fn)(void* display, void* surface,
                                   int width, int height);
typedef void (*pad_set_fn)(uint16_t buttons, const uint8_t analog[8],
                           int16_t lx, int16_t ly, int16_t rx, int16_t ry);
typedef void (*apu_shutdown_fn)(void* apu_state);
typedef int (*xa2_active_fn)(void);
typedef unsigned (*xa2_underruns_fn)(void);
typedef uint64_t (*xa2_played_fn)(void);
// Stall diagnostics (7d-9), todos opcionais como o audio: uma libgame.so
// empacotada antes da 7d-9 nao os exporta e o jogo roda igual, so sem os
// contadores no heartbeat/status. g_d3d8_presents e dado (contador de
// dev_Present no runtime); xbox_kernel_call_count e funcao; os tres
// g_xbox_last_wait_* sao dados do registrador da ultima espera.
typedef long long (*kernel_call_count_fn)(void);

struct RuntimeApi {
    memory_layout_init_fn memory_layout_init = nullptr;
    void_fn memory_layout_shutdown = nullptr;
    memory_base_fn get_memory_base = nullptr;
    memory_offset_fn get_memory_offset = nullptr;
    mapped_size_fn get_mapped_size = nullptr;
    apu_init_fn apu_init_standalone = nullptr;
    void** apu_state_ptr = nullptr;  // &g_apu_state em libgame.so
    ohci_init_fn ohci_init = nullptr;
    input_init_fn input_init = nullptr;
    kernel_init_fn kernel_init = nullptr;
    void_fn kernel_shutdown = nullptr;
    path_init_fn path_init = nullptr;
    thunk_address_fn get_thunk_address = nullptr;
    kernel_bridge_init_fn kernel_bridge_init = nullptr;
    recomp_lookup_fn recomp_lookup = nullptr;
    dispatch_init_fn dispatch_init = nullptr;
    posix_mmio_fault_fn posix_mmio_fault = nullptr;
    set_egl_surface_fn set_egl_surface = nullptr;
    pad_set_fn pad_set = nullptr;  // opcional: so existe a partir da 7b
    // Audio (7c), todos opcionais: uma libgame.so antiga nao os exporta
    // e o jogo roda sem diagnostico de audio, em vez de abortar o boot.
    apu_shutdown_fn apu_shutdown = nullptr;
    xa2_active_fn xa2_is_active = nullptr;
    xa2_underruns_fn xa2_underruns = nullptr;
    xa2_played_fn xa2_samples_played = nullptr;
    // Stall diagnostics (7d-9), opcionais como o audio.
    volatile unsigned long long* d3d8_presents_ptr = nullptr;
    kernel_call_count_fn kernel_call_count = nullptr;
    volatile uint32_t* last_wait_handle_ptr = nullptr;
    volatile uint64_t* last_wait_start_ms_ptr = nullptr;
    volatile uint64_t* last_wait_end_ms_ptr = nullptr;
};

static void* g_libgame_handle = nullptr;
static RuntimeApi g_rt;
// Estado da APU devolvido por mcpx_apu_init_standalone (7c): guardado
// aqui para o shutdown (mcpx_apu_shutdown) -- o *g_rt.apu_state_ptr e o
// global lido pelo hook MMIO, este e o ponteiro para o teardown.
static void* g_apu_state_instance = nullptr;

// Entrada (7b): o estado do pad 0 escrito pela UI (toque/gamepad) antes
// da libgame.so existir fica aqui e e descarregado no resolve_runtime().
// Depois do load, nativeSetPadState escreve direto no runtime. O flag
// dirty preserva a semantica do MOH: o pad so passa a existir depois
// de um primeiro write real, nunca por um flush de zeros no boot.
struct PadSnapshot {
    uint16_t buttons = 0;
    uint8_t analog[8] = {0, 0, 0, 0, 0, 0, 0, 0};
    int16_t lx = 0, ly = 0, rx = 0, ry = 0;
};
static std::mutex g_pad_mutex;
static PadSnapshot g_pad_pending;
static bool g_pad_pending_dirty = false;
static bool g_pad_forwarded_once = false;

static bool resolve_runtime(void) {
    if (g_libgame_loaded) return true;
    dlerror();
    g_libgame_handle = dlopen("libgame.so", RTLD_NOW | RTLD_LOCAL);
    if (!g_libgame_handle) {
        const char* err = dlerror();
        char line[512];
        snprintf(line, sizeof(line),
                 "Runtime: dlopen(libgame.so) failed: %s",
                 err ? err : "(no error)");
        appendPlayerLog(line);
        g_runtime_status = "libgame.so not found (no game installed)";
        return false;
    }
    // Resolve e checa cada simbolo; o primeiro ausente aborta o boot.
    // dlsym de g_apu_state (dado, nao funcao) devolve o endereco do
    // ponteiro global, para o jogador atribuir o estado da APU -- o
    // mcpx_apu_init_standalone so preenche o estado interno, nao o
    // global lido pelo hook MMIO (ver relatorio 7a, secao 2).
#define RESOLVE(field, name)                                              \
    do {                                                                  \
        dlerror();                                                        \
        g_rt.field = reinterpret_cast<decltype(g_rt.field)>(              \
            dlsym(g_libgame_handle, name));                               \
        if (!g_rt.field) {                                                \
            char line[256];                                               \
            snprintf(line, sizeof(line),                                  \
                     "Runtime: dlsym(%s) failed in libgame.so", name);    \
            appendPlayerLog(line);                                        \
            g_runtime_status = "libgame.so is missing a runtime symbol"; \
            return false;                                                 \
        }                                                                 \
    } while (0)
    RESOLVE(memory_layout_init, "xbox_MemoryLayoutInit");
    RESOLVE(memory_layout_shutdown, "xbox_MemoryLayoutShutdown");
    RESOLVE(get_memory_base, "xbox_GetMemoryBase");
    RESOLVE(get_memory_offset, "xbox_GetMemoryOffset");
    RESOLVE(get_mapped_size, "xbox_GetMappedSize");
    RESOLVE(apu_init_standalone, "mcpx_apu_init_standalone");
    RESOLVE(ohci_init, "xbox_OhciInit");
    RESOLVE(input_init, "xbox_InputInit");
    RESOLVE(kernel_init, "xbox_kernel_init");
    RESOLVE(kernel_shutdown, "xbox_kernel_shutdown");
    RESOLVE(path_init, "xbox_path_init");
    RESOLVE(get_thunk_address, "xbox_kernel_get_thunk_address");
    RESOLVE(kernel_bridge_init, "xbox_kernel_bridge_init");
    RESOLVE(recomp_lookup, "recomp_lookup");
    RESOLVE(dispatch_init, "recomp_dispatch_init");
    RESOLVE(posix_mmio_fault, "xbox_PosixMmioFault");
    RESOLVE(set_egl_surface, "d3d8_android_set_egl_surface");
#undef RESOLVE
    // player_pad_set e OPCIONAL: uma libgame.so empacotada antes da 7b
    // (patch sem o provedor) nao o exporta; o jogo roda sem entrada de
    // toque/gamepad nesse caso, em vez de abortar o boot.
    dlerror();
    g_rt.pad_set = reinterpret_cast<pad_set_fn>(
        dlsym(g_libgame_handle, "player_pad_set"));
    if (g_rt.pad_set) {
        {
            std::lock_guard<std::mutex> lock(g_pad_mutex);
            if (g_pad_pending_dirty) {
                g_rt.pad_set(g_pad_pending.buttons, g_pad_pending.analog,
                             g_pad_pending.lx, g_pad_pending.ly,
                             g_pad_pending.rx, g_pad_pending.ry);
            }
        }
        appendPlayerLog("Runtime: pad provider resolved (player_pad_set)");
    } else {
        appendPlayerLog("Runtime: player_pad_set not in libgame.so "
                        "(packaging build before 7b); touch/gamepad disabled");
    }
    dlerror();
    g_rt.apu_state_ptr = reinterpret_cast<void**>(
        dlsym(g_libgame_handle, "g_apu_state"));
    if (!g_rt.apu_state_ptr) {
        appendPlayerLog(
            "Runtime: dlsym(g_apu_state) failed in libgame.so");
        g_runtime_status = "libgame.so is missing g_apu_state";
        return false;
    }
    // Audio (7c): todos opcionais, mesmo padrao do pad_set. Uma
    // libgame.so empacotada antes da 7c nao os exporta; o jogo roda
    // igual, so sem o shutdown da APU nem o estado de audio no status.
    dlerror();
    g_rt.apu_shutdown = reinterpret_cast<apu_shutdown_fn>(
        dlsym(g_libgame_handle, "mcpx_apu_shutdown"));
    dlerror();
    g_rt.xa2_is_active = reinterpret_cast<xa2_active_fn>(
        dlsym(g_libgame_handle, "xa2_is_active"));
    dlerror();
    g_rt.xa2_underruns = reinterpret_cast<xa2_underruns_fn>(
        dlsym(g_libgame_handle, "xa2_underruns"));
    dlerror();
    g_rt.xa2_samples_played = reinterpret_cast<xa2_played_fn>(
        dlsym(g_libgame_handle, "xa2_samples_played"));
    if (g_rt.apu_shutdown && g_rt.xa2_is_active && g_rt.xa2_underruns &&
        g_rt.xa2_samples_played) {
        appendPlayerLog("Runtime: audio API resolved (mcpx_apu_shutdown, xa2_*)");
    } else {
        appendPlayerLog("Runtime: audio API not in libgame.so "
                        "(packaging build before 7c); no APU shutdown, no audio status");
    }
    // Stall diagnostics (7d-9): contadores do runtime, todos opcionais.
    // Uma libgame.so anterior a 7d-9 nao os exporta; o jogo roda igual,
    // so sem presents/kcalls/wait no heartbeat e no status.
    dlerror();
    g_rt.d3d8_presents_ptr = reinterpret_cast<volatile unsigned long long*>(
        dlsym(g_libgame_handle, "g_d3d8_presents"));
    dlerror();
    g_rt.kernel_call_count = reinterpret_cast<kernel_call_count_fn>(
        dlsym(g_libgame_handle, "xbox_kernel_call_count"));
    dlerror();
    g_rt.last_wait_handle_ptr = reinterpret_cast<volatile uint32_t*>(
        dlsym(g_libgame_handle, "g_xbox_last_wait_handle"));
    dlerror();
    g_rt.last_wait_start_ms_ptr = reinterpret_cast<volatile uint64_t*>(
        dlsym(g_libgame_handle, "g_xbox_last_wait_start_ms"));
    dlerror();
    g_rt.last_wait_end_ms_ptr = reinterpret_cast<volatile uint64_t*>(
        dlsym(g_libgame_handle, "g_xbox_last_wait_end_ms"));
    if (g_rt.d3d8_presents_ptr && g_rt.kernel_call_count &&
        g_rt.last_wait_handle_ptr && g_rt.last_wait_start_ms_ptr &&
        g_rt.last_wait_end_ms_ptr) {
        appendPlayerLog("Runtime: stall diagnostics resolved "
                        "(g_d3d8_presents, xbox_kernel_call_count, "
                        "g_xbox_last_wait_*)");
    } else {
        appendPlayerLog("Runtime: stall diagnostics not in libgame.so "
                        "(packaging build before 7d-9); no presents/kcalls/wait "
                        "in heartbeat");
    }
    g_libgame_loaded = true;
    appendPlayerLog("Runtime: libgame.so loaded, all entry points resolved");
    return true;
}

// ---------------------------------------------------------------------------
// Handler de falta MMIO (POSIX) -- metade Android do VEH do desktop
// ---------------------------------------------------------------------------
// O runtime arma traps PROT_NONE nas janelas da APU/AC97/OHCI: sem este
// handler, o primeiro acesso do jogo a um registrador do dispositivo
// morre com SIGSEGV. Uma falta que xbox_PosixMmioFault declina (acesso
// realmente invalido) cai no handler fatal, que so registra e re-levanta
// o sinal com o handler padrao. So em AArch64: nas outras arquiteturas
// xbox_PosixMmioFault devolve 0 sempre (sem decodificador).

#if defined(__aarch64__)
static void fatalSignalHandler(int sig, siginfo_t* info, void* /*ctx*/) {
    char line[256];
    snprintf(line, sizeof(line),
             "FATAL NATIVE SIGNAL %d at %p (si_code=%d); "
             "not a trapped-MMIO fault",
             sig, info ? info->si_addr : nullptr,
             info ? info->si_code : 0);
    appendPlayerLog(line);
    signal(sig, SIG_DFL);
    raise(sig);
}

// 7d-1 (MOH round 34, portado): emulação do load de -1.
//
// Um LOAD do jogo a partir do VA guest 0xFFFFFFFF atravessa o topo
// do espaço de 4 GB: o byte 0xFFFFFFFF é o último mapeado e a falta
// é reportada no primeiro byte não-mapeado (base+0x100000000).
// Nenhum acesso legítimo do jogo faz isso — só um ponteiro
// envenenado com -1. O handler, ANTES de entregar a falta ao
// xbox_PosixMmioFault, testa: fault exatamente em base+0x100000000,
// instrução é LOAD (nunca store; FP/SIMD recusado), e emula o load
// como 0 com o próprio decodificador A64 do runtime
// (mmio_emulate_a64, vendado acima), que resolve o registrador
// destino e o avanço do pc. Chaveado por RECOMP_NEG1_READ_ZERO
// (default 1; =0 volta a crashar). O contador é publicado pelo
// heartbeat; o handler NÃO loga (appendPlayerLog abre arquivo e não
// é async-signal-safe). O switch é cacheado na instalação do
// handler: getenv não é seguro em handler de sinal.
//
// NÃO portado da mesma família: a emulação typename da round 52 do
// MOH (moh_typename_read_emulated) — instância específica do MOH
// (tabela luaT_typenames 0x34B1A0, tags Lua 0..8), sem endereço
// genérico por jogo, e nunca exercida no aparelho (zero [TYPENAME]
// no log da build 52).
static volatile sig_atomic_t g_neg1_reads_emulated = 0;
static int g_neg1_read_zero_enabled = -1;  /* -1 = não inicializado, default on */

static void player_neg1_read_zero_init(void)
{
    if (g_neg1_read_zero_enabled < 0) {
        const char* v = getenv("RECOMP_NEG1_READ_ZERO");
        g_neg1_read_zero_enabled = (v && *v && atoi(v) == 0) ? 0 : 1;
    }
}

static bool player_neg1_read_zero_enabled(void)
{
    /* Signal-safe: leitura simples do cache. Cache não inicializado
     * (-1) lê como habilitado (o default). */
    return g_neg1_read_zero_enabled != 0;
}

static uint64_t neg1_read_zero(void*, uint32_t, int) { return 0; }
static void neg1_write_never(void*, uint32_t, uint64_t, int) {}

static bool player_neg1_read_emulated(void* rawContext, uintptr_t fault)
{
    if (!player_neg1_read_zero_enabled())
        return false;
    if (!g_rt.get_memory_offset)
        return false;
    const uintptr_t base = (uintptr_t)g_rt.get_memory_offset();
    if (base == 0 || fault < base)
        return false;
    if ((uint64_t)fault - (uint64_t)base != 0x100000000ull)
        return false;
    ucontext_t* uc = static_cast<ucontext_t*>(rawContext);
    if (!uc)
        return false;
    /* A instrução tem de ser um LOAD (nunca emular um store).
     * Single load/store-register (op 7): opc 1/2/3 são loads, opc 0
     * é store. Par (op 5): L==1 é load pair. FP/SIMD (V==1) é
     * recusado. Espelha a classificação do decoder, mas só filtra
     * a direção; a emulação em si é do decoder. */
    const uint32_t insn = *(const uint32_t*)(uintptr_t)uc->uc_mcontext.pc;
    const uint32_t op = (insn >> 27) & 7u;
    const uint32_t isV = (insn >> 26) & 1u;
    bool isLoad = false;
    if (op == 7u && !isV) {
        const uint32_t opc = (insn >> 22) & 3u;
        isLoad = (opc == 1u || opc == 2u || opc == 3u);
    } else if (op == 5u && !isV) {
        const uint32_t mode = (insn >> 23) & 7u;
        const uint32_t isL = (insn >> 22) & 1u;
        isLoad = (mode >= 1u && mode <= 3u && isL == 1u);
    }
    if (!isLoad)
        return false;
    if (!mmio_emulate_a64(uc, 0, nullptr, neg1_read_zero, neg1_write_never))
        return false;
    ++g_neg1_reads_emulated;
    return true;
}

static void mmioFaultHandler(int sig, siginfo_t* info, void* rawContext) {
    if (info && sig == SIGSEGV &&
        (info->si_code == SEGV_MAPERR || info->si_code == SEGV_ACCERR) &&
        player_neg1_read_emulated(rawContext, (uintptr_t)info->si_addr))
        return;
    if (info && g_rt.posix_mmio_fault &&
        g_rt.posix_mmio_fault(rawContext, (uintptr_t)info->si_addr))
        return;
    fatalSignalHandler(sig, info, rawContext);
}

static void installMmioFaultHandler() {
    player_neg1_read_zero_init();  /* 7d-1: cache do switch antes de qualquer falta */
    struct sigaction action{};
    action.sa_sigaction = mmioFaultHandler;
    sigfillset(&action.sa_mask);
    action.sa_flags = SA_SIGINFO;
    sigaction(SIGSEGV, &action, nullptr);
    sigaction(SIGBUS, &action, nullptr);
    appendPlayerLog(
        "Runtime: POSIX MMIO fault handler installed "
        "(APU/AC97/OHCI via xbox_PosixMmioFault; -1 read emulated, 7d-1)");
}
#else
static void installMmioFaultHandler() {
    appendPlayerLog(
        "Runtime: MMIO fault handler skipped (not AArch64)");
}
#endif

// ---------------------------------------------------------------------------
// GOT-hook (utilitário, 7d-1) — SEM chamadores nesta fase
// ---------------------------------------------------------------------------
// Portado de moh_install_got_hook (MOH): dado um símbolo, resolve-o
// por dlsym(RTLD_DEFAULT), localiza o ELF que o contém por dladdr,
// percorre PT_DYNAMIC (DT_SYMTAB/DT_STRTAB/DT_JMPREL/DT_PLTRELSZ/
// DT_PLTREL), acha o R_AARCH64_JUMP_SLOT do símbolo e reescreve o
// slot GOT com o hook, devolvendo o endereço original. Nenhum
// endereço de jogo nele — os chamadores é que seriam específicos.
// Existe para os futuros manual files por jogo (7d-2 em diante); um
// utilitário sem chamador não muda comportamento e não pode quebrar
// o boot. A validação real é o primeiro manual file que o usar.
// [[maybe_unused]]: sem chamadores nesta fase; sem ele, -Wall
// reclamaria de função estática não usada.
[[maybe_unused]] static void* player_install_got_hook(const char* tag, const char* symbol,
                                     uintptr_t hookAddr)
{
    dlerror();
    void* real = dlsym(RTLD_DEFAULT, symbol);
    if (!real) {
        char line[192];
        snprintf(line, sizeof(line),
                 "[%s] entry hook NOT installed: dlsym(%s) failed",
                 tag, symbol);
        appendPlayerLog(line);
        return nullptr;
    }
    Dl_info info{};
    if (!dladdr(real, &info) || !info.dli_fbase) {
        char line[192];
        snprintf(line, sizeof(line),
                 "[%s] entry hook NOT installed: dladdr failed", tag);
        appendPlayerLog(line);
        return nullptr;
    }
    const uintptr_t base = (uintptr_t)info.dli_fbase;
    const Elf64_Ehdr* ehdr =
        reinterpret_cast<const Elf64_Ehdr*>(base);
    if (memcmp(ehdr->e_ident, ELFMAG, SELFMAG) != 0 ||
        ehdr->e_ident[EI_CLASS] != ELFCLASS64 ||
        ehdr->e_ident[EI_DATA] != ELFDATA2LSB) {
        char line[192];
        snprintf(line, sizeof(line),
                 "[%s] entry hook NOT installed: not a 64-bit LE ELF",
                 tag);
        appendPlayerLog(line);
        return nullptr;
    }
    const Elf64_Phdr* phdrs =
        reinterpret_cast<const Elf64_Phdr*>(base + ehdr->e_phoff);
    const Elf64_Phdr* dynPh = nullptr;
    const Elf64_Phdr* firstLoad = nullptr;
    for (int i = 0; i < ehdr->e_phnum; ++i) {
        if (phdrs[i].p_type == PT_LOAD && !firstLoad)
            firstLoad = &phdrs[i];
        if (phdrs[i].p_type == PT_DYNAMIC) dynPh = &phdrs[i];
    }
    if (!dynPh || !firstLoad || firstLoad->p_vaddr != 0) {
        char line[192];
        snprintf(line, sizeof(line),
                 "[%s] entry hook NOT installed: no PT_DYNAMIC or"
                 " first LOAD vaddr != 0",
                 tag);
        appendPlayerLog(line);
        return nullptr;
    }
    const Elf64_Dyn* dyn =
        reinterpret_cast<const Elf64_Dyn*>(base + dynPh->p_vaddr);
    uintptr_t symtab = 0, strtab = 0, jmprel = 0, pltrelsz = 0,
              pltrel = 0;
    for (const Elf64_Dyn* d = dyn; d->d_tag != DT_NULL; ++d) {
        switch (d->d_tag) {
            case DT_SYMTAB: symtab = (uintptr_t)d->d_un.d_ptr; break;
            case DT_STRTAB: strtab = (uintptr_t)d->d_un.d_ptr; break;
            case DT_JMPREL: jmprel = (uintptr_t)d->d_un.d_ptr; break;
            case DT_PLTRELSZ:
                pltrelsz = (uintptr_t)d->d_un.d_val; break;
            case DT_PLTREL: pltrel = (uintptr_t)d->d_un.d_val; break;
            default: break;
        }
    }
    if (!symtab || !strtab || !jmprel || !pltrelsz ||
        pltrel != DT_RELA) {
        char line[192];
        snprintf(line, sizeof(line),
                 "[%s] entry hook NOT installed: missing"
                 " DT_JMPREL/DT_SYMTAB/DT_STRTAB or PLTREL != RELA",
                 tag);
        appendPlayerLog(line);
        return nullptr;
    }
    const Elf64_Sym* syms =
        reinterpret_cast<const Elf64_Sym*>(base + symtab);
    const char* strs = reinterpret_cast<const char*>(base + strtab);
    const Elf64_Rela* rels =
        reinterpret_cast<const Elf64_Rela*>(base + jmprel);
    const size_t nrel = pltrelsz / sizeof(Elf64_Rela);
    uintptr_t gotSlot = 0;
    for (size_t i = 0; i < nrel; ++i) {
        if (ELF64_R_TYPE(rels[i].r_info) != R_AARCH64_JUMP_SLOT)
            continue;
        const uint32_t si = ELF64_R_SYM(rels[i].r_info);
        if (strcmp(strs + syms[si].st_name, symbol) == 0) {
            gotSlot = base + rels[i].r_offset;
            break;
        }
    }
    if (!gotSlot) {
        char line[192];
        snprintf(line, sizeof(line),
                 "[%s] entry hook NOT installed: no JUMP_SLOT for %s",
                 tag, symbol);
        appendPlayerLog(line);
        return nullptr;
    }
    const uintptr_t oldVal =
        *reinterpret_cast<volatile uintptr_t*>(gotSlot);
    const long pageSize = sysconf(_SC_PAGESIZE);
    if (pageSize <= 0) {
        char line[192];
        snprintf(line, sizeof(line),
                 "[%s] entry hook NOT installed: bad page size", tag);
        appendPlayerLog(line);
        return nullptr;
    }
    const uintptr_t ps = (uintptr_t)pageSize;
    const uintptr_t firstPage = gotSlot & ~(ps - 1);
    const uintptr_t lastPage =
        (gotSlot + sizeof(uintptr_t) - 1) & ~(ps - 1);
    bool needMprotect = true;
    int origProt = PROT_READ;
    {
        FILE* maps = fopen("/proc/self/maps", "r");
        if (maps) {
            char mline[512];
            while (fgets(mline, sizeof(mline), maps)) {
                unsigned long lo = 0, hi = 0;
                char perms[8] = {0};
                if (sscanf(mline, "%lx-%lx %7s", &lo, &hi,
                           perms) == 3 &&
                    gotSlot >= (uintptr_t)lo &&
                    gotSlot < (uintptr_t)hi) {
                    needMprotect = (strchr(perms, 'w') == nullptr);
                    origProt = 0;
                    if (strchr(perms, 'r')) origProt |= PROT_READ;
                    if (strchr(perms, 'w')) origProt |= PROT_WRITE;
                    if (strchr(perms, 'x')) origProt |= PROT_EXEC;
                    break;
                }
            }
            fclose(maps);
        }
    }
    uintptr_t changedUpTo = firstPage;
    if (needMprotect) {
        for (uintptr_t p = firstPage; p <= lastPage; p += ps) {
            if (mprotect(reinterpret_cast<void*>(p), ps,
                         PROT_READ | PROT_WRITE) != 0) {
                for (uintptr_t q = firstPage; q < p; q += ps)
                    (void)mprotect(reinterpret_cast<void*>(q), ps,
                                   origProt);
                char line[192];
                snprintf(line, sizeof(line),
                         "[%s] entry hook NOT installed:"
                         " mprotect RW failed",
                         tag);
                appendPlayerLog(line);
                return nullptr;
            }
            changedUpTo = p;
        }
    }
    *reinterpret_cast<volatile uintptr_t*>(gotSlot) = hookAddr;
    if (needMprotect) {
        for (uintptr_t p = firstPage; p <= changedUpTo; p += ps)
            (void)mprotect(reinterpret_cast<void*>(p), ps, origProt);
    }
    if (*reinterpret_cast<volatile uintptr_t*>(gotSlot) != hookAddr) {
        char line[192];
        snprintf(line, sizeof(line),
                 "[%s] entry hook NOT installed:"
                 " GOT write did not stick",
                 tag);
        appendPlayerLog(line);
        return nullptr;
    }
    char line[256];
    snprintf(line, sizeof(line),
             "[%s] entry hook installed: GOT slot 0x%08lX"
             " (was 0x%016lX) -> wrapper 0x%016lX",
             tag, (unsigned long)(gotSlot - base),
             (unsigned long)oldVal, (unsigned long)hookAddr);
    appendPlayerLog(line);
    return real;
}

// ---------------------------------------------------------------------------
// Diagnósticos de boot (7d-1): heartbeat + maps summary
// ---------------------------------------------------------------------------
// O heartbeat do MOH faz muito mais do que diagnosticar (reparos
// 26E380/string-table, heap audit) — tudo específico do MOH e fora
// desta fase. O heartbeat do jogador loga a cada 2 s só o que o
// jogador já vê: stage, runtime_stage, frames, áudio (7c) e o
// contador NEG1. Sem tocar no TLS do jogo (decisão da 7a).
//
// DECISÃO (ponto em aberto do relatório de análise, resolvido aqui):
// os acessórios de diagnóstico no runtime (recomp_diag_icall_count /
// last_icall / esp) NÃO entram no patch v2. Uma função que lesse o
// TLS a partir da thread do heartbeat leria o TLS DA PRÓPRIA thread
// do heartbeat (zeros), não o da thread do jogo — o watchdog do
// 0.19.0 só funciona porque a thread do jogo entrega os endereços
// das suas células TLS (s_watchdog_esp/s_watchdog_regs). E o
// watchdog NÃO é um substituto: xbox_WatchdogStart não tem nenhum
// chamador no 0.19.0, e o thread dele é um tripwire one-shot —
// dorme N segundos, despeja o estado e chama _exit(3). Setar um
// default de RECOMP_WATCHDOG_SECS no jogador mataria um jogo saudável
// após N segundos. O equivalente correto (a thread do jogo registrar
// as células TLS para leitura externa) é mais invasivo do que esta
// fase justifica; fica para uma fase futura, se um log pedir icall/esp.
// O heartbeat fica com o estado visível do jogador; o watchdog segue
// opt-in por env, sem default.
//
// O maps summary é genérico e pequeno: uma vez no boot, lista as
// regiões libgame/libplayer + base.apk/libEGL/libGLESv2 e o total
// mapeado — prova que a libgame carregou e onde ela caiu.
static std::atomic<bool> g_heartbeat_running{false};
static std::thread g_heartbeat_thread;
static bool g_heartbeat_started = false;  // sob g_game_dir_mutex

static void formatAudioInfo(char* out, size_t n)
{
    if (!g_apu_state_instance) {
        snprintf(out, n, "audio=not started");
    } else if (g_rt.xa2_is_active && g_rt.xa2_samples_played &&
               g_rt.xa2_underruns) {
        snprintf(out, n,
                 "audio=%s played=%llu frames underruns=%u",
                 g_rt.xa2_is_active() ? "active" : "INACTIVE",
                 (unsigned long long)g_rt.xa2_samples_played(),
                 g_rt.xa2_underruns());
    } else {
        snprintf(out, n, "audio=unknown (old libgame.so)");
    }
}

// 7d-9: ms desde o boot no relogio monotonico. steady_clock e
// CLOCK_MONOTONIC no Android/Linux: mesma epoca dos GetTickCount64() do
// runtime, entao a idade da espera e comparavel com o registrador.
static long long monotonicNowMs()
{
    return std::chrono::duration_cast<std::chrono::milliseconds>(
               std::chrono::steady_clock::now().time_since_epoch())
        .count();
}

// 7d-9: diagnostico de stall para o heartbeat e o status na tela.
// presents = frames que o jogo apresentou via dev_Present (0 = o jogo nunca
// chegou ao loop de frames); kcalls = chamadas de kernel despachadas pelo
// thunk (parado = nenhuma thread do jogo esta falando com o kernel);
// wait = a ultima espera entrada ainda sem retorno ("0xHANDLE:Ns" — uma
// thread do jogo esta parada dentro dela). Leituras sao diagnosticas; um
// valor rasgado por corrida nao muda a conclusao (congelado ou nao).
static void formatStallInfo(char* out, size_t n)
{
    unsigned long long presents = 0;
    long long kcalls = -1;
    if (g_rt.d3d8_presents_ptr)
        presents = *g_rt.d3d8_presents_ptr;
    if (g_rt.kernel_call_count)
        kcalls = g_rt.kernel_call_count();
    if (!g_rt.d3d8_presents_ptr && !g_rt.kernel_call_count) {
        snprintf(out, n, "presents=? kcalls=?");
        return;
    }
    if (g_rt.last_wait_handle_ptr && g_rt.last_wait_start_ms_ptr &&
        g_rt.last_wait_end_ms_ptr) {
        uint32_t h = *g_rt.last_wait_handle_ptr;
        uint64_t start = *g_rt.last_wait_start_ms_ptr;
        uint64_t end = *g_rt.last_wait_end_ms_ptr;
        if (h && start && end < start) {
            long long age_ms = monotonicNowMs() - (long long)start;
            if (age_ms < 0) age_ms = 0;
            snprintf(out, n, "presents=%llu kcalls=%lld wait=0x%08X:%llds",
                     presents, kcalls, h, age_ms / 1000);
            return;
        }
    }
    snprintf(out, n, "presents=%llu kcalls=%lld", presents, kcalls);
}

static void heartbeatThreadMain()
{
    while (g_heartbeat_running.load()) {
        std::this_thread::sleep_for(std::chrono::seconds(2));
        if (!g_heartbeat_running.load()) break;
        char audio_info[160];
        formatAudioInfo(audio_info, sizeof(audio_info));
        char stall_info[160];
        formatStallInfo(stall_info, sizeof(stall_info));
        char line[480];
        snprintf(line, sizeof(line),
                 "[HB] t=+%.1fs stage=%d runtime_stage=%d render_frames=%llu "
                 "%s %s neg1_emulated=%d",
                 bootElapsedMs() / 1000.0,
                 g_stage.load(), g_runtime_stage.load(), g_frames.load(),
                 audio_info, stall_info, (int)g_neg1_reads_emulated);
        appendPlayerLog(line);
    }
}

static void startHeartbeat()
{
    if (g_heartbeat_started) return;
    g_heartbeat_running.store(true);
    g_heartbeat_thread = std::thread(heartbeatThreadMain);
    g_heartbeat_started = true;
}

static void stopHeartbeat()
{
    if (!g_heartbeat_started) return;
    g_heartbeat_running.store(false);
    if (g_heartbeat_thread.joinable()) g_heartbeat_thread.join();
    g_heartbeat_started = false;
}

static void appendMapsSummary()
{
    FILE* maps = fopen("/proc/self/maps", "r");
    if (!maps) return;
    char mline[1024];
    unsigned long long total = 0;
    int mappings = 0;
    int shown = 0;
    appendPlayerLog("[MAPS] process mappings (libgame/libplayer + apk/EGL/GLES):");
    while (fgets(mline, sizeof(mline), maps)) {
        unsigned long lo = 0, hi = 0;
        char perms[8] = {0};
        unsigned long offset = 0;
        char dev[16] = {0};
        unsigned long inode = 0;
        char path[512] = {0};
        const int n = sscanf(mline, "%lx-%lx %7s %lx %15s %lu %511[^\n]",
                             &lo, &hi, perms, &offset, dev, &inode, path);
        if (n < 6) continue;
        mappings++;
        total += (unsigned long long)(hi - lo);
        if (n < 7) continue;
        if (strstr(path, "libgame") || strstr(path, "libplayer") ||
            strstr(path, "base.apk") || strstr(path, "libEGL") ||
            strstr(path, "libGLESv2")) {
            if (shown < 20) {
                shown++;
                char line[1024];
                snprintf(line, sizeof(line), "[MAPS] %lx-%lx %s %s",
                         lo, hi, perms, path);
                appendPlayerLog(line);
            }
        }
    }
    fclose(maps);
    char line[192];
    snprintf(line, sizeof(line),
             "[MAPS] total: %d mappings, %llu KiB",
             mappings, total / 1024ull);
    appendPlayerLog(line);
}

// ---------------------------------------------------------------------------
// XBE: leitura e decodificacao do entry point / kernel thunk
// ---------------------------------------------------------------------------
// Generico (formato XBE): entry e thunk vao XORados no cabecalho.
// Portado de inspectXbeLocked() do MOH, sem nada especifico do jogo.

static uint32_t readLe32(const std::vector<uint8_t>& bytes, size_t offset) {
    return static_cast<uint32_t>(bytes[offset]) |
        (static_cast<uint32_t>(bytes[offset + 1]) << 8) |
        (static_cast<uint32_t>(bytes[offset + 2]) << 16) |
        (static_cast<uint32_t>(bytes[offset + 3]) << 24);
}

static void inspectXbeLocked() {
    g_xbe_entry = 0;
    g_xbe_kernel_thunk = 0;
    g_xbe_validation = "default.xbe not found";
    std::ifstream input(g_game_dir + "/default.xbe",
                        std::ios::binary | std::ios::ate);
    if (!input) return;
    const auto length = input.tellg();
    g_xbe_image.clear();
    if (length < 0x164) { g_xbe_validation = "XBE header truncated"; return; }
    if (static_cast<uint64_t>(length) > 512ull * 1024ull * 1024ull) {
        g_xbe_validation = "XBE exceeds 512 MiB safety limit";
        return;
    }
    g_xbe_image.resize(static_cast<size_t>(length));
    input.seekg(0);
    if (!input.read(reinterpret_cast<char*>(g_xbe_image.data()), length)) {
        g_xbe_image.clear();
        g_xbe_validation = "Could not read complete XBE image";
        return;
    }
    std::vector<uint8_t> header(g_xbe_image.begin(),
                                g_xbe_image.begin() + 0x164);
    if (header[0] != 'X' || header[1] != 'B' ||
        header[2] != 'E' || header[3] != 'H') {
        g_xbe_validation = "Invalid XBEH signature";
        return;
    }
    const uint32_t base = readLe32(header, 0x104);
    const uint32_t imageSize = readLe32(header, 0x10C);
    const uint32_t entryRaw = readLe32(header, 0x128);
    const uint32_t thunkRaw = readLe32(header, 0x158);
    const uint32_t retailEntry = entryRaw ^ 0xA8FC57ABu;
    const uint32_t debugEntry = entryRaw ^ 0x94859D4Bu;
    const uint64_t imageEnd = static_cast<uint64_t>(base) + imageSize;
    const bool retail = retailEntry >= base && retailEntry < imageEnd;
    const bool debug = debugEntry >= base && debugEntry < imageEnd;
    if (!retail && !debug) {
        g_xbe_validation = "XBEH valid, but encoded entry is outside image";
        return;
    }
    const bool isDebug = !retail && debug;
    g_xbe_entry = isDebug ? debugEntry : retailEntry;
    g_xbe_kernel_thunk = thunkRaw ^ (isDebug ? 0xEFB1F152u : 0x5B6D40B6u);
    g_xbe_validation = (g_xbe_entry && g_xbe_kernel_thunk)
        ? "XBEH valid; decoded entry and kernel thunk"
        : "XBEH valid, but decoded entry point or kernel thunk is zero";
}

// ---------------------------------------------------------------------------
// Bootstrap do runtime (ordem do main.c do desktop, passos 1-7)
// ---------------------------------------------------------------------------
// Roda na render thread, que e a thread dona do contexto EGL e do TLS
// de registradores do jogo (MemoryLayoutInit poe g_esp = XBOX_STACK_TOP
// na thread que a chama -- o jogador nunca toca no TLS do jogo).

static void shutdownRuntimeLocked() {
    appendPlayerLog("Runtime: shutdown requested");
    // 7d-1: para o heartbeat antes de desmontar o runtime.
    stopHeartbeat();
    if (!g_libgame_loaded) {
        appendPlayerLog("Runtime: nothing to shut down (libgame not loaded)");
        return;
    }
    // Audio (7c): desliga a APU ANTES do kernel e da memoria. O
    // mcpx_apu_shutdown junta a frame thread da APU (que le a RAM
    // guest) e fecha o stream AAudio; sem ele, o stream ficava aberto
    // depois da saida do jogo e uma segunda tentativa de boot criava
    // uma segunda instancia da APU por cima da primeira (duas threads
    // submetendo no mesmo ring). O upstream e o MOH tambem nao chamam
    // -- no desktop o processo morre, no MOH o jogo nao reinicia no
    // mesmo processo -- mas o jogador permite retry, entao aqui e
    // necessario. Ordem: APU -> kernel -> memoria.
    if (g_apu_state_instance) {
        if (g_rt.apu_shutdown) {
            g_rt.apu_shutdown(g_apu_state_instance);
            appendPlayerLog("Audio: APU shut down (AAudio stream closed)");
        } else {
            appendPlayerLog("Audio: APU shutdown unavailable "
                            "(old libgame.so); AAudio stream left open");
        }
        g_apu_state_instance = nullptr;
        if (g_rt.apu_state_ptr) *g_rt.apu_state_ptr = nullptr;
    }
    if (g_kernel_started) {
        g_rt.kernel_shutdown();
        g_kernel_started = false;
    }
    if (g_memory_started) {
        g_rt.memory_layout_shutdown();
        g_memory_started = false;
    }
    appendPlayerLog("Runtime: shutdown complete");
}

static void initializeRuntimeLocked() {
    // Switches genericos do runtime, so se ainda nao definidos (o
    // testador pode sobrescrever pelo ambiente). Os valores sao os do
    // main.c do desktop / MOH, menos os especificos do MOH (RECOMP_FPS
    // e RECOMP_APU_LAG*, que nao existem no 0.19.0 ou sao do jogo).
    // RECOMP_KEBUGCHECK_HALT tem default 1 no proprio runtime (patch
    // 7a); RECOMP_FILE_CASE_INSENSITIVE nao e preciso (o 0.19.0 ja tem
    // fold_case em kernel_path.c).
    // RECOMP_EXT_VMA=1 (7d-8, mesmo que o port do MOH — ADR 0003):
    // reserva a janela inteira de 4 GB do guest como PROT_NONE e
    // recorta as janelas de endereco fixo de dentro dela. Sem isso, o
    // span cobre so RAM + espelhos (1856 MB) e a janela contigua de
    // 64 MB em 0x80000000 cai no host base+2 GB, onde o loader ja
    // colocou o APK e as libs Adreno — MapViewOfFileEx/VirtualAlloc
    // falham com erro 8 (MAP_FIXED_NOREPLACE) e o jogo morre no
    // primeiro toque em 0x80010000 (log da run #9, 20:47 -03). Com a
    // reserva, a janela contigua, NV2A, MCPX, flash, kernel e tiled
    // sao recortados do span e mapeiam. guest_vmem continua
    // desligado sem o switch no ambiente (o handover so acontece
    // quando ext_vma_span() retorna nao-zero).
    static const char* const kRuntimeDefaults[][2] = {
        {"RECOMP_EXT_VMA", "1"},
        {"RECOMP_PB_EXEC", "1"},
        {"RECOMP_VBLANK", "paced"},
        {"RECOMP_AC97_READY", "1"},
        {"RECOMP_GUEST_LOCK", "1"},
        {"RECOMP_TITLE_KEVENTS", "1"},
        {"RECOMP_DISPATCH_GATE", "1"},
        {"RECOMP_FLUSH_AHEAD", "262144"},
    };
    for (const auto& kv : kRuntimeDefaults) {
        if (!getenv(kv[0])) setenv(kv[0], kv[1], 1);
    }
    appendPlayerLog("Runtime: generic runtime switches configured");

    if (!resolve_runtime()) {
        g_runtime_stage.store(-1);
        return;
    }
    // 7d-1: heartbeat (a cada 2 s, estado visível do jogador) e maps
    // summary (uma vez no boot). O heartbeat para no
    // shutdownRuntimeLocked, em todos os caminhos de saída.
    appendMapsSummary();
    startHeartbeat();
    // O jogo precisa da surface ANTES de criar o device: entrega a
    // surface corrente agora que set_egl_surface existe (no primeiro
    // boot attachSurface ainda nao podia entregar).
    g_rt.set_egl_surface(g_egl_display, g_egl_surface, g_egl_width,
                         g_egl_height);
    appendPlayerLog("Runtime: EGL surface delivered to D3D8 backend");
    if (g_xbe_image.empty() || !g_xbe_entry || !g_xbe_kernel_thunk) {
        g_runtime_stage.store(-1);
        g_runtime_status = "no valid XBE imported";
        appendPlayerLog("Runtime: no valid XBE; cannot start");
        return;
    }

    logStep("BEGIN", "MemoryLayoutInit");
    g_runtime_status = "mapping Xbox guest memory and loading XBE sections";
    if (!g_rt.memory_layout_init(g_xbe_image.data(), g_xbe_image.size())) {
        g_runtime_stage.store(-1);
        g_runtime_status = "Xbox guest memory initialization failed";
        appendPlayerLog("Runtime: guest memory initialization FAILED");
        logStep("END", "MemoryLayoutInit FAILED");
        return;
    }
    g_memory_started = true;
    appendPlayerLog("Runtime: Xbox guest memory initialized");
    logStep("END", "MemoryLayoutInit");

    // APU bootstrap, em ordem de desktop: logo apos MemoryLayoutInit,
    // antes do OHCI e do kernel, com os registradores travados por
    // RECOMP_AC97_READY. Sem ele, o DirectSound do jogo gira para
    // sempre no handshake do DSP (gap #2 do BOOT-HANG-DIAGNOSIS).
    logStep("BEGIN", "APU bootstrap");
    void* apu_state = g_rt.apu_init_standalone(
        static_cast<uint8_t*>(g_rt.get_memory_base()));
    if (!apu_state) {
        g_runtime_stage.store(-1);
        g_runtime_status = "emulated APU failed to initialise";
        appendPlayerLog("Runtime: emulated APU FAILED to initialise");
        logStep("END", "APU bootstrap FAILED");
        shutdownRuntimeLocked();
        return;
    }
    *g_rt.apu_state_ptr = apu_state;
    g_apu_state_instance = apu_state;
    appendPlayerLog("Runtime: emulated APU up");
    // Audio (7c): o mcpx_apu_init_standalone devolve nao-NULL mesmo
    // quando o xa2_init falha (cai no fallback waveOut, que no Android
    // e um stub inerte -- o jogo roda mudo). Sem esta checagem, um
    // AAudio morto so apareceria no log. O estado tambem vai para o
    // nativeStatus(), para o teste de aparelho provar que ha som.
    if (g_rt.xa2_is_active) {
        if (g_rt.xa2_is_active()) {
            appendPlayerLog("Audio: APU up, AAudio output active (48 kHz stereo)");
        } else {
            appendPlayerLog("Audio: APU up, but AAudio output INACTIVE -- "
                            "game will run silent (see [AAudio]/[APU] lines above)");
        }
    } else {
        appendPlayerLog("Audio: APU up; AAudio state unknown (old libgame.so)");
    }
    logStep("END", "APU bootstrap");

    // Entrada: OHCI para o jogo enumerar um pad, e a camada de input.
    // O pad 0 responde pelo teclado virtual do runtime e pelo provedor
    // do jogador (player_pad_set, 7b); sem estado injetado, o pad fica
    // NOT_CONNECTED ate o primeiro toque/gamepad.
    logStep("BEGIN", "OHCI+InputInit");
    g_rt.ohci_init();
    g_rt.input_init();
    g_runtime_stage.store(2);
    logStep("END", "OHCI+InputInit");

    logStep("BEGIN", "kernel_init");
    g_rt.kernel_init();
    g_kernel_started = true;
    appendPlayerLog("Runtime: Xbox kernel initialized");
    logStep("END", "kernel_init");
    g_runtime_stage.store(3);

    // Desktop order (main.c Step 4): game/save paths apos o kernel,
    // antes da ponte de thunks.
    const std::string save_dir = g_game_dir + "/../saves";
    g_rt.path_init(g_game_dir.c_str(), save_dir.c_str());
    appendPlayerLog("Runtime: game/save paths set");

    uint32_t thunk_va = 0, thunk_count = 0;
    g_rt.get_thunk_address(&thunk_va, &thunk_count);
    if (!g_rt.get_memory_base() || !thunk_va || !thunk_count) {
        g_runtime_stage.store(-2);
        g_runtime_status =
            "guest memory loaded, but XBE kernel thunk table is unavailable";
        appendPlayerLog("Runtime: kernel thunk table validation FAILED");
        shutdownRuntimeLocked();
        return;
    }

    logStep("BEGIN", "kernel bridge");
    g_rt.kernel_bridge_init();
    appendPlayerLog("Runtime: Xbox kernel thunk bridge installed");
    logStep("END", "kernel bridge");
    g_runtime_stage.store(4);

    logStep("BEGIN", "dispatcher lookup");
    if (!g_rt.recomp_lookup(g_xbe_entry)) {
        g_runtime_stage.store(-3);
        g_runtime_status =
            "kernel ready, but generated dispatcher has no function "
            "for the XBE entry VA";
        appendPlayerLog("Runtime: generated dispatcher lookup FAILED");
        logStep("END", "dispatcher lookup FAILED");
        shutdownRuntimeLocked();
        return;
    }
    appendPlayerLog("Runtime: generated dispatcher lookup succeeded");
    logStep("END", "dispatcher lookup");

    // Desktop order (main.c Step 6/7): tabela flat de dispatch antes do
    // jogo rodar. Sem ela, cada chamada indireta faz busca binaria em
    // toda a tabela de funcoes. Falha nao e fatal (a busca continua).
    logStep("BEGIN", "recomp_dispatch_init");
    if (!g_rt.dispatch_init())
        appendPlayerLog("Runtime: flat dispatch unavailable; "
                        "indirect calls will use the binary search");
    else
        appendPlayerLog("Runtime: flat dispatch table built");
    logStep("END", "recomp_dispatch_init");
    g_runtime_stage.store(5);
    g_runtime_status = "starting recompiled XBE entry point";

    entry_fn entry = g_rt.recomp_lookup(g_xbe_entry);
    if (!entry) {
        g_runtime_stage.store(-3);
        g_runtime_status =
            "kernel ready, but generated dispatcher has no function "
            "for the XBE entry VA";
        shutdownRuntimeLocked();
        return;
    }
    appendPlayerLog("Runtime: calling generated XBE entry point");

    // Instala o handler de falta MMIO agora: os traps foram armados em
    // MemoryLayoutInit/OhciInit, e daqui em diante qualquer acesso do
    // jogo aos registradores tem de chegar a xbox_PosixMmioFault.
    installMmioFaultHandler();

    entry();
    appendPlayerLog("Runtime: entry point returned");
    shutdownRuntimeLocked();
    g_runtime_stage.store(6);
    g_runtime_status = "game exited";
}

// ---------------------------------------------------------------------------
// Render thread: EGL + loop de espera + bootstrap sob demanda
// ---------------------------------------------------------------------------

static void renderLoop(ANativeWindow* window) {
    g_stage.store(1);
    g_error.store(0);
    g_frames.store(0);
    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (display == EGL_NO_DISPLAY || !eglInitialize(display, nullptr, nullptr)) {
        appendPlayerLog("Renderer: eglInitialize failed");
        ANativeWindow_release(window);
        g_running.store(false);
        return;
    }
    const EGLint configAttrs[] = {
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
        EGL_NONE
    };
    EGLConfig config = nullptr;
    EGLint configCount = 0;
    if (!eglChooseConfig(display, configAttrs, &config, 1, &configCount) ||
        configCount < 1) {
        appendPlayerLog("Renderer: eglChooseConfig failed");
        eglTerminate(display);
        ANativeWindow_release(window);
        g_running.store(false);
        return;
    }
    const EGLint contextAttrs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    EGLContext context =
        eglCreateContext(display, config, EGL_NO_CONTEXT, contextAttrs);
    if (context == EGL_NO_CONTEXT) {
        appendPlayerLog("Renderer: EGL context creation failed");
        eglTerminate(display);
        ANativeWindow_release(window);
        g_running.store(false);
        return;
    }

    // A surface EGL e destacavel: a thread de UI so enfileira pedidos;
    // todas as chamadas EGL ficam na render thread, dona da surface.
    EGLSurface surface = EGL_NO_SURFACE;
    bool surface_attached = false;
    auto detachSurface = [&]() {
        if (surface != EGL_NO_SURFACE) {
            eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE,
                           EGL_NO_CONTEXT);
            eglDestroySurface(display, surface);
            surface = EGL_NO_SURFACE;
        }
        if (g_rt.set_egl_surface)
            g_rt.set_egl_surface(EGL_NO_DISPLAY, EGL_NO_SURFACE, 0, 0);
        g_egl_display = EGL_NO_DISPLAY;
        g_egl_surface = EGL_NO_SURFACE;
        g_egl_width = 0;
        g_egl_height = 0;
        if (window) { ANativeWindow_release(window); window = nullptr; }
        surface_attached = false;
    };
    auto attachSurface = [&](ANativeWindow* newWindow) -> bool {
        if (!newWindow) return false;
        EGLSurface newSurface =
            eglCreateWindowSurface(display, config, newWindow, nullptr);
        if (newSurface == EGL_NO_SURFACE) return false;
        if (!eglMakeCurrent(display, newSurface, newSurface, context)) {
            eglDestroySurface(display, newSurface);
            return false;
        }
        GLint w = 0, h = 0;
        eglQuerySurface(display, newSurface, EGL_WIDTH, &w);
        eglQuerySurface(display, newSurface, EGL_HEIGHT, &h);
        surface = newSurface;
        window = newWindow;
        surface_attached = true;
        g_egl_display = display;
        g_egl_surface = newSurface;
        g_egl_width = (int)w;
        g_egl_height = (int)h;
        // A surface so pode ser entregue ao runtime depois que a
        // libgame.so foi carregada (o simbolo vive nela). Antes do
        // primeiro start, set_egl_surface e nulo e a entrega acontece
        // no bootstrap; depois, cada reattach entrega de novo.
        // (Na pratica o start carrega a libgame antes de entry(); a
        // entrega aqui cobre o reattach com o jogo ja rodando.)
        if (g_rt.set_egl_surface)
            g_rt.set_egl_surface(display, surface, (int)w, (int)h);
        return true;
    };
    if (!attachSurface(window)) {
        appendPlayerLog("Renderer: EGL window surface creation failed");
        eglDestroyContext(display, context);
        eglTerminate(display);
        ANativeWindow_release(window);
        g_running.store(false);
        return;
    }

    // Nunca rodar codigo do jogo no arranque do processo: o usuario
    // pede o start explicitamente, depois da importacao do XBE.
    appendPlayerLog("Renderer: EGL context ready; waiting for explicit game start");
    g_stage.store(4);

    // Sem warm-up D3D via COM: o jogo cria o proprio device pelo thunk
    // do kernel quando entry() roda; o ramo EGL de d3d_CreateDevice usa
    // a display/surface entregues acima. Enquanto espera, so um clear
    // GLES (tela de espera) para provar que o contexto esta vivo.
    while (g_running.load()) {
        {
            std::lock_guard<std::mutex> lock(g_surface_mutex);
            if (g_detach_requested) {
                g_detach_requested = false;
                if (g_pending_window) {
                    ANativeWindow_release(g_pending_window);
                    g_pending_window = nullptr;
                }
                detachSurface();
                appendPlayerLog(
                    "Renderer: surface detached; guest keeps running in background");
            }
            if (g_pending_window) {
                ANativeWindow* newWindow = g_pending_window;
                g_pending_window = nullptr;
                detachSurface();
                if (attachSurface(newWindow)) {
                    appendPlayerLog(
                        "Renderer: surface reattached; presenting resumed");
                } else {
                    appendPlayerLog(
                        "Renderer: surface reattach failed; guest keeps "
                        "running without presenting");
                    ANativeWindow_release(newWindow);
                }
            }
        }
        if (g_start_requested.exchange(false)) {
            appendPlayerLog("UI: render thread accepted game start request");
            std::lock_guard<std::mutex> lock(g_game_dir_mutex);
            initializeRuntimeLocked();
            {
                char line[256];
                snprintf(line, sizeof(line),
                         "UI: initialization attempt finished; runtime_stage=%d "
                         "status=%s",
                         g_runtime_stage.load(), g_runtime_status.c_str());
                appendPlayerLog(line);
            }
            // entry() bloqueia a render thread enquanto o jogo roda; ao
            // voltar, o jogo terminou: sai do loop e desmonta o EGL.
            if (g_runtime_stage.load() == 6) break;
            // Se o boot falhou, volta a esperar outro pedido de start
            // (o usuario pode corrigir o jogo e tentar de novo).
            if (g_runtime_stage.load() < 0) {
                appendPlayerLog(
                    "UI: boot failed; waiting for another start request");
            }
        }
        if (surface_attached) {
            glClearColor(23.0f / 255.0f, 54.0f / 255.0f, 93.0f / 255.0f, 1.0f);
            glClear(GL_COLOR_BUFFER_BIT);
            eglSwapBuffers(display, surface);
            g_frames.fetch_add(1);
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(16));
    }

    {
        std::lock_guard<std::mutex> lock(g_game_dir_mutex);
        shutdownRuntimeLocked();
        appendPlayerLog("Renderer: EGL teardown complete");
    }
    {
        std::lock_guard<std::mutex> lock(g_surface_mutex);
        if (g_pending_window) {
            ANativeWindow_release(g_pending_window);
            g_pending_window = nullptr;
        }
        g_detach_requested = false;
    }
    detachSurface();
    eglDestroyContext(display, context);
    eglTerminate(display);
    g_running.store(false);
}

// ---------------------------------------------------------------------------
// JNI
// ---------------------------------------------------------------------------

extern "C" JNIEXPORT void JNICALL
Java_com_example_xboxrecompplayer_GameActivity_nativeConfigureLogging(
    JNIEnv* env, jobject, jstring directory) {
    const char* chars =
        directory ? env->GetStringUTFChars(directory, nullptr) : nullptr;
    if (chars) {
        snprintf(g_log_path, sizeof(g_log_path), "%s/player-runtime.log",
                 chars);
        env->ReleaseStringUTFChars(directory, chars);
        // Redireciona o stderr do processo para o log: os fprintf do
        // runtime passam a chegar ao arquivo partilhavel.
        int fd = open(g_log_path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC,
                      0600);
        if (fd >= 0) {
            (void)dup2(fd, STDERR_FILENO);
            // fd fica aberto de proposito ate o fim do processo.
        }
        appendPlayerLog("Diagnostics: player log started");
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_xboxrecompplayer_GameActivity_nativeSetGameDirectory(
    JNIEnv* env, jobject, jstring path) {
    const char* chars = path ? env->GetStringUTFChars(path, nullptr) : nullptr;
    {
        std::lock_guard<std::mutex> lock(g_game_dir_mutex);
        g_game_dir = chars ? chars : "";
        inspectXbeLocked();
        char importMessage[256];
        snprintf(importMessage, sizeof(importMessage),
                 "Import: XBE bytes=%zu entry=0x%08X thunk=0x%08X validation=%s",
                 g_xbe_image.size(), g_xbe_entry, g_xbe_kernel_thunk,
                 g_xbe_validation.c_str());
        appendPlayerLog(importMessage);
        if (!g_xbe_image.empty() && g_xbe_entry && g_xbe_kernel_thunk) {
            g_runtime_stage.store(1);
            g_runtime_status = "waiting for EGL render thread";
        }
        g_xbe_entry_cached = g_xbe_entry;
        g_xbe_thunk_cached = g_xbe_kernel_thunk;
        g_xbe_bytes_cached = g_xbe_image.size();
        snprintf(g_xbe_validation_cached, sizeof(g_xbe_validation_cached),
                 "%s", g_xbe_validation.c_str());
    }
    if (chars) env->ReleaseStringUTFChars(path, chars);
    g_start_requested.store(false);
    appendPlayerLog("Import: game directory selected and XBE inspected");
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_xboxrecompplayer_GameActivity_nativeRequestGameStart(
    JNIEnv*, jobject) {
    g_start_requested.store(true);
    char line[192];
    snprintf(line, sizeof(line),
             "UI: game start requested; renderer_running=%d xbe_bytes=%zu "
             "entry=0x%08X thunk=0x%08X libgame=%d",
             g_running.load() ? 1 : 0, g_xbe_image.size(), g_xbe_entry,
             g_xbe_kernel_thunk, g_libgame_loaded ? 1 : 0);
    appendPlayerLog(line);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_xboxrecompplayer_GameActivity_nativeSetPadState(
    JNIEnv*, jobject, jint buttons, jint a, jint b, jint x, jint y,
    jint black, jint white, jint lt, jint rt, jint lx, jint ly, jint rx, jint ry) {
    // Mesma assinatura do MOH (14 ints: botoes + 8 analogicos + 4 eixos).
    // Escreve sempre no snapshot pendente; se a libgame ja foi carregada,
    // encaminha na hora para player_pad_set. Antes do load, o snapshot
    // e descarregado no resolve_runtime() -- o toque antes do INICIAR
    // JOGO nao se perde. Uma linha de log so no primeiro forward: o
    // caminho e chamado a cada mudanca de entrada, nao pode logar sempre.
    const uint8_t analog[8] = {
        (uint8_t)a, (uint8_t)b, (uint8_t)x, (uint8_t)y,
        (uint8_t)black, (uint8_t)white, (uint8_t)lt, (uint8_t)rt };
    std::lock_guard<std::mutex> lock(g_pad_mutex);
    g_pad_pending.buttons = (uint16_t)buttons;
    memcpy(g_pad_pending.analog, analog, sizeof g_pad_pending.analog);
    g_pad_pending.lx = (int16_t)lx;
    g_pad_pending.ly = (int16_t)ly;
    g_pad_pending.rx = (int16_t)rx;
    g_pad_pending.ry = (int16_t)ry;
    g_pad_pending_dirty = true;
    if (g_rt.pad_set) {
        g_rt.pad_set(g_pad_pending.buttons, g_pad_pending.analog,
                     g_pad_pending.lx, g_pad_pending.ly,
                     g_pad_pending.rx, g_pad_pending.ry);
        if (!g_pad_forwarded_once) {
            g_pad_forwarded_once = true;
            appendPlayerLog("Input: first pad state forwarded to runtime");
        }
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_xboxrecompplayer_GameActivity_nativeStatus(
    JNIEnv* env, jobject) {
    char message[768];
    // Audio (7c): estado vivo do AAudio, para o teste de aparelho provar
    // que ha som sem precisar ouvir: played sobe enquanto o jogo toca,
    // underruns sobe quando o mixer passa fome. Sem APU iniciada, o
    // audio ainda nao existe; sem os simbolos, a libgame.so e anterior
    // a 7c. As leituras sao atomicas no runtime, seguras na UI thread.
    // (7d-1: o mesmo formato vai para a linha do heartbeat.)
    char audio_info[160];
    formatAudioInfo(audio_info, sizeof(audio_info));
    char stall_info[160];
    formatStallInfo(stall_info, sizeof(stall_info));
    const bool xbeReady =
        !g_xbe_image.empty() && g_xbe_entry && g_xbe_kernel_thunk;
    snprintf(message, sizeof(message),
             "stage=%d render_frames=%llu error=0x%08X libgame=%s. XBE %s "
             "(%zu bytes); %s; entry=0x%08X thunk=0x%08X; runtime_stage=%d (%s). %s %s",
             g_stage.load(), g_frames.load(),
             static_cast<unsigned int>(g_error.load()),
             g_libgame_loaded ? "loaded" : "not loaded",
             xbeReady ? "imported" : "not imported", g_xbe_bytes_cached,
             g_xbe_validation_cached, g_xbe_entry_cached, g_xbe_thunk_cached,
             g_runtime_stage.load(), g_runtime_status.c_str(), audio_info,
             stall_info);
    return env->NewStringUTF(message);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_xboxrecompplayer_GameActivity_nativeStart(
    JNIEnv* env, jobject, jobject javaSurface) {
    ANativeWindow* newWindow = ANativeWindow_fromSurface(env, javaSurface);
    if (!newWindow) {
        appendPlayerLog("Renderer: nativeStart got no window; surface ignored");
        return;
    }
    if (g_running.exchange(true)) {
        // Render thread ja viva (rotacao, ou volta do background):
        // enfileira um reattach da surface. O jogo continua rodando.
        std::lock_guard<std::mutex> lock(g_surface_mutex);
        if (g_pending_window) ANativeWindow_release(g_pending_window);
        g_pending_window = newWindow;
        appendPlayerLog("Renderer: surface reattach queued");
        return;
    }
    if (g_thread.joinable()) g_thread.join();
    g_thread = std::thread(renderLoop, newWindow);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_xboxrecompplayer_GameActivity_nativeSurfaceLost(
    JNIEnv*, jobject) {
    // So a surface EGL vai embora. A render thread continua e o jogo
    // continua rodando; o present volta no proximo nativeStart.
    // Deliberadamente nao e nativeStop: parar aqui e o que matava o
    // jogo a cada ida para o background no MOH.
    std::lock_guard<std::mutex> lock(g_surface_mutex);
    g_detach_requested = true;
    appendPlayerLog("Renderer: surface loss reported; detach queued");
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_xboxrecompplayer_GameActivity_nativeShutdown(
    JNIEnv*, jobject) {
    g_running.store(false);
    std::lock_guard<std::mutex> lock(g_game_dir_mutex);
    shutdownRuntimeLocked();
    g_runtime_status = "runtime shut down";
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_xboxrecompplayer_GameActivity_nativeStop(
    JNIEnv*, jobject) {
    g_running.store(false);
    if (g_thread.joinable()) g_thread.join();
}
