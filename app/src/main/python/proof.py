"""Prova minima do passo 4 (alternativa B): Chaquopy + capstone + tools.

Chamado a partir de MainActivity via Python.getInstance().getModule("proof").
Retorna uma string com o resultado; em caso de erro, a excecao sobe para o Java.
"""
import sys


def check():
    out = []
    out.append("python: " + sys.version.split()[0])
    import capstone
    out.append("capstone: " + capstone.__version__)
    md = capstone.Cs(capstone.CS_ARCH_X86, capstone.CS_MODE_32)
    md.detail = True
    insns = list(md.disasm(b"\x55\x89\xe5\x83\xec\x08\x90", 0x1000))
    out.append("disasm: " + "; ".join(
        "%x: %s %s" % (i.address, i.mnemonic, i.op_str) for i in insns))
    import tools.recomp
    import tools.disasm
    import tools.xbe_parser
    out.append("tools import ok: recomp, disasm, xbe_parser")
    return "\n".join(out)
