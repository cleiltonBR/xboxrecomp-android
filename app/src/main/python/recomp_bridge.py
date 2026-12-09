"""Ponte in-app do pipeline XboxRecomp (passo 6, alternativa B).

Roda o pipeline REAL dentro do Python embutido (Chaquopy), sem CLI e sem
``sys.argv``: os ``__main__`` das tools chamam ``sys.exit()`` (o do disasm
sempre, no fim; o do recomp nos erros), o que mataria o interpretador do app.
Por isso a ponte usa as APIs diretas, na mesma ordem e com os mesmos
parametros que o pipeline de linha de comando do passo 1:

    1. ``tools.xbe_parser`` - XBEParser.parse() + export_json()
    2. ``tools.disasm``    - Disassembler(...).run()  (text_only, como no passo 1)
    3. ``tools.recomp``    - BatchTranslator + translate_batch()  (--all:
       get_functions_by_category() sem filtro, como no passo 1)

Entrada: caminho real de arquivo do XBE (o app copia o XBE escolhido via SAF
para um arquivo interno temporario - o Python trabalha com caminho, nao com
``content://``). Saida: ``recompiled.c`` + ``summary.json`` dentro de
``work_dir`` (um diretorio por jogo, sob o filesDir do app).

O retorno e uma string JSON (o Java le como string; evita as conversoes
mapa/lista do Chaquopy): ``{"ok": true, ...}`` ou
``{"ok": false, "stage": ..., "error": ..., "traceback": ...}``.

Progresso: a ponte grava ``work_dir/progress.json`` a cada etapa
(``{"stage": ..., "detail": ...}``); a Activity le esse arquivo por polling
e atualiza a tela. O ``stdout``/``stderr`` das tools e capturado e so a cauda
vai para o campo ``log`` do resultado - sem isso o logcat inundaria.
"""

import contextlib
import hashlib
import io
import json
import os
import shutil
import sys
import time
import traceback


def _write_progress(work_dir, stage, detail=""):
    try:
        os.makedirs(work_dir, exist_ok=True)
        with open(os.path.join(work_dir, "progress.json"), "w",
                  encoding="utf-8") as fh:
            json.dump({"stage": stage, "detail": detail}, fh)
    except Exception:
        pass  # progresso e informativo; nunca pode quebrar a recompilacao


def _sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def _sanitize(name):
    """Nome seguro para diretorio: so letras, digitos, '-' e '_'."""
    keep = "".join(c if (c.isalnum() or c in "-_") else "_" for c in name)
    return keep.strip("_") or "jogo"


def recompile(xbe_path, work_dir, game_name=None):
    """Recompila um XBE. Retorna uma string JSON com o resumo ou o erro."""
    t0 = time.time()
    log = io.StringIO()
    result = {"ok": False, "stage": "inicio", "xbe": xbe_path}
    try:
        if not os.path.isfile(xbe_path):
            raise FileNotFoundError("XBE nao encontrado: %s" % xbe_path)
        xbe_size = os.path.getsize(xbe_path)
        if xbe_size == 0:
            raise ValueError("XBE vazio: %s" % xbe_path)
        result["xbe_size"] = xbe_size
        result["xbe_name"] = os.path.basename(xbe_path)

        os.makedirs(work_dir, exist_ok=True)
        analysis_json = os.path.join(work_dir, "analysis.json")
        disasm_dir = os.path.join(work_dir, "disasm")
        recomp_dir = os.path.join(work_dir, "recomp")
        for d in (disasm_dir, recomp_dir):
            os.makedirs(d, exist_ok=True)

        # Etapa 1 - parser do XBE.
        _write_progress(work_dir, "parser", "A ler o cabecalho do XBE...")
        result["stage"] = "parser"
        with contextlib.redirect_stdout(log), \
                contextlib.redirect_stderr(log):
            from tools.xbe_parser.xbe_parser import XBEParser, export_json
            parser = XBEParser(xbe_path)
            xbe = parser.parse()
            export_json(xbe, analysis_json)
        title = (getattr(xbe.certificate, "title_name", "") or "").strip()
        title_id = "0x%08X" % getattr(xbe.certificate, "title_id", 0)
        result["title"] = title or result["xbe_name"]
        result["title_id"] = title_id
        if game_name:
            result["title"] = game_name

        # Etapa 2 - desmontagem (so .text, como no passo 1).
        _write_progress(work_dir, "disasm",
                        "A desmontar o codigo do jogo...")
        result["stage"] = "disasm"
        with contextlib.redirect_stdout(log), \
                contextlib.redirect_stderr(log):
            from tools.disasm import config as disasm_config
            disasm_config.configure_from_xbe(xbe_path)
            from tools.disasm.disasm import Disassembler
            disassembler = Disassembler(
                xbe_path=xbe_path,
                analysis_json=analysis_json,
                output_dir=disasm_dir,
                text_only=True,
                force=True,  # diretorio de trabalho novo por jogo; sem cache
            )
            if not disassembler.run():
                raise RuntimeError(
                    "A desmontagem falhou (Disassembler.run() devolveu False)")

        funcs_path = os.path.join(disasm_dir, "functions.json")
        labels_path = os.path.join(disasm_dir, "labels.json")
        if not os.path.isfile(funcs_path):
            raise RuntimeError(
                "functions.json nao foi gerado pela desmontagem")

        # Etapa 3 - recompilacao (--all: todas as categorias).
        _write_progress(work_dir, "recomp",
                        "A traduzir as funcoes para C...")
        result["stage"] = "recomp"
        with contextlib.redirect_stdout(log), \
                contextlib.redirect_stderr(log):
            from tools.recomp import config as recomp_config
            recomp_config.configure_from_xbe(xbe_path)
            if game_name:
                recomp_config.set_game_name(game_name)
            from tools.recomp.translator import BatchTranslator
            from tools.recomp.output import write_summary
            translator = BatchTranslator(
                xbe_path=xbe_path,
                func_json_path=funcs_path,
                labels_json_path=labels_path
                if os.path.isfile(labels_path) else None,
                identified_json_path=None,  # sem func_id: sem classificacao
                abi_json_path=None,         # sem abi_analysis: sem dados de ABI
                output_dir=recomp_dir,
            )
            funcs = translator.get_functions_by_category()
            stats = translator.translate_batch(funcs)

            # Alvos chamados mas nunca definidos (fix run #2, 2026-12-09).
            #
            # O modo de arquivo unico (translate_batch) nao emite os stubs
            # de alvos nao resolvidos nem as declaracoes deles - so o modo
            # --split (translate_batch_split) faz isso. O MOH tem 242
            # alvos assim (saltos p/ o meio de outras funcoes na regiao
            # 0x002D82F1-0x002F8ABE, ex. sub_002D82F1): sem declaracao, o
            # clang 18 do NDK trata a chamada implicita como erro
            # (-Werror=implicit-function-declaration e padrao no C99+) e
            # o empacotamento falha com 281 erros. O calculo abaixo copia
            # o do translate_batch_split; os corpos dos stubs usam os
            # proprios helpers do translator (_stub_ret_bytes e
            # _stub_epilogue, que leem os bytes do XBE) - e por isso isto
            # tem de ser feito aqui, na geracao: no workflow o XBE nao
            # existe e o `ret N` / os pops do epilogo seriam chute (no
            # MOH, 59 dos 242 alvos tem popped != 0).
            from tools.recomp.translator import _func_ident as _fi
            _defined = {_fi(a, i.get("name", "sub_%08X" % a))
                        for a, i in funcs}
            unresolved = {
                addr: name
                for addr, name
                in translator.translator.lifter.referenced_calls.items()
                if name not in _defined
            }
            stats["unresolved_stubs"] = len(unresolved)
            write_summary(stats, recomp_dir)

            if unresolved:
                _t = translator.translator
                _lines = [
                    "/**",
                    " * Unresolved call target stubs",
                    " * %d addresses called by translated code but not"
                    % len(unresolved),
                    " * detected as functions - typically mid-function "
                    "entry points.",
                    " * Auto-generated by tools/recomp.",
                    " */",
                    "",
                    "#define RECOMP_GENERATED_CODE",
                    '#include "recomp_functions.h"',
                    "#include <math.h>",
                    "",
                ]
                _lines.append(
                    "/* A target inside another function is that "
                    "function's code entered")
                _lines.append(
                    " * at the target (entry_stub). The rest: each stub "
                    "consumes the return address its caller pushed,")
                _lines.append(
                    " * exactly as a real 'ret' would. An empty body "
                    "leaves esp 4 bytes")
                _lines.append(
                    " * low, and the caller then reads every subsequent "
                    "stack slot off by")
                _lines.append(
                    " * one - which surfaces far from here, as corrupted "
                    "callee-saved")
                _lines.append(
                    " * registers or a garbage local. Args are not popped: "
                    "the callee's")
                _lines.append(
                    " * stdcall byte count is read from the target's own "
                    "bytes where")
                _lines.append(
                    " * they end in a `ret N` -- guessing cdecl there "
                    "silently walks")
                _lines.append(
                    " * esp off by N on every call. */")
                _lines.append("")
                _lines += [
                    "#include <stdio.h>",
                    "#include <stdlib.h>",
                    "",
                    "static int recomp_stub_log_on(void)",
                    "{",
                    "    static int on = -1;",
                    "    if (on < 0) {",
                    '        const char *e = getenv("RECOMP_STUB_LOG");',
                    "        on = e && *e && *e != '0';",
                    "    }",
                    "    return on;",
                    "}",
                    "",
                    "#define RECOMP_STUB_HIT(va) do { static int _seen; \\",
                    "    if (!_seen && recomp_stub_log_on()) { _seen = 1; \\",
                    '        fprintf(stderr, "[STUB] unresolved 0x%08X reached, " \\',
                    '                "return 0x%08X esp 0x%08X\\n", (unsigned)(va), \\',
                    "                (unsigned)MEM32(g_esp), (unsigned)g_esp); \\",
                    "        fflush(stderr); } } while (0)",
                    "",
                ]
                for _addr in sorted(unresolved):
                    _epi = _t._stub_epilogue(_addr)
                    if _epi and _epi[0]:
                        _regs, _n = _epi
                        _body = " ".join(
                            "g_%s = MEM32(g_esp); g_esp += 4;" % _r
                            for _r in _regs)
                        _note = "; ".join("pop %s" % _r for _r in _regs) \
                            + "; ret %d" % _n
                        _lines.append(
                            "void %s(void) { RECOMP_STUB_HIT(0x%08X); %s "
                            "g_esp += %d; /* 0x%08X: %s */ }"
                            % (unresolved[_addr], _addr, _body, 4 + _n,
                               _addr, _note))
                        continue
                    _popped = _t._stub_ret_bytes(_addr)
                    _note = ("ret %d" % _popped) if _popped \
                        else "not detected"
                    _lines.append(
                        "void %s(void) { RECOMP_STUB_HIT(0x%08X); "
                        "g_esp += %d; /* 0x%08X: %s */ }"
                        % (unresolved[_addr], _addr, 4 + _popped,
                           _addr, _note))
                _lines.append("")
                _stubs_path = os.path.join(
                    recomp_dir, "recomp_stubs_unresolved.c")
                with open(_stubs_path, "w", encoding="utf-8") as _fh:
                    _fh.write("\n".join(_lines))

                # As declaracoes dos stubs vao para o bloco de forward
                # declarations do recompiled.c (o .c nao inclui o header)
                # e para o header, antes do #endif.
                _decls = "".join(
                    "void %s(void);\n" % unresolved[a]
                    for a in sorted(unresolved))
                _c_path = os.path.join(recomp_dir, "recompiled.c")
                with open(_c_path, "r", encoding="utf-8") as _fh:
                    _c_text = _fh.read()
                _marker = "/* Forward declarations */\n"
                if _marker in _c_text:
                    _c_text = _c_text.replace(_marker,
                                               _marker + _decls, 1)
                    with open(_c_path, "w", encoding="utf-8") as _fh:
                        _fh.write(_c_text)

            # Tabela de dispatch + header: o modo de arquivo unico nao os
            # gera, mas o empacotamento precisa deles - recomp_lookup() (que
            # resolve chamadas indiretas) so existe na tabela, gerada pelo
            # modo --split. Sem ela o link do jogo ficaria com
            # recomp_lookup indefinido. O header declara as funcoes para a
            # tabela; recomp_lookup_manual continua por conta do arquivo
            # manual de cada jogo (template recomp_manual.c) - o workflow de
            # empacotamento usa um stub ate o jogo ter o seu.
            from tools.recomp.output import generate_header
            from tools.recomp.translator import _func_ident
            header_path = os.path.join(recomp_dir, "recomp_functions.h")
            generate_header(funcs, header_path,
                            abi_db=translator.abi_db,
                            title=translator.title)
            if unresolved:
                with open(header_path, "r", encoding="utf-8") as _fh:
                    _h_text = _fh.read()
                _h_decls = ("\n/* Unresolved call targets (stubbed) */\n"
                            + "".join(
                                "void %s(void);\n" % unresolved[a]
                                for a in sorted(unresolved)))
                _h_text = _h_text.replace(
                    "#endif /* RECOMP_FUNCTIONS_H */",
                    _h_decls + "\n#endif /* RECOMP_FUNCTIONS_H */", 1)
                with open(header_path, "w", encoding="utf-8") as _fh:
                    _fh.write(_h_text)
            dispatch_path = os.path.join(recomp_dir, "recomp_dispatch.c")
            entries = [(addr,
                        _func_ident(addr, info.get(
                            "name", "sub_%08X" % addr)), None)
                       for addr, info in funcs]
            translator._write_dispatch_table(
                entries, dispatch_path, "recomp_functions.h")

        c_file = os.path.join(recomp_dir, "recompiled.c")
        if not os.path.isfile(c_file):
            raise RuntimeError("recompiled.c nao foi gerado")
        result.update({
            "ok": True,
            "stage": "done",
            "functions_total": stats.get("total", 0),
            "translated": stats.get("translated", 0),
            "failed": stats.get("failed", 0),
            "unresolved_stubs": stats.get("unresolved_stubs", 0),
            "lines": stats.get("total_lines", 0),
            "c_file": c_file,
            "c_size": os.path.getsize(c_file),
            "c_sha256": _sha256(c_file),
            "dispatch_file": dispatch_path,
            "dispatch_size": os.path.getsize(dispatch_path),
            "header_file": header_path,
            "elapsed_s": round(time.time() - t0, 1),
        })
        _write_progress(work_dir, "done",
                        "%d/%d funcoes" % (result["translated"],
                                           result["functions_total"]))
    except BaseException as e:  # noqa: BLE001 - tudo vira erro legivel no app
        result["ok"] = False
        result["error"] = "%s: %s" % (type(e).__name__, e)
        tb = traceback.format_exc()
        result["traceback"] = "\n".join(tb.splitlines()[-25:])
        _write_progress(work_dir, "error", result["error"])
    finally:
        tail = log.getvalue()
        if len(tail) > 4000:
            tail = "...(cortado)...\n" + tail[-4000:]
        result["log"] = tail
        result["elapsed_s"] = round(time.time() - t0, 1)
    return json.dumps(result, ensure_ascii=False)

