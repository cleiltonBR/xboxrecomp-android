package com.example.xboxrecompplayer;

/**
 * Estado do pad da porta 0, partilhado entre toque, gamepad fisico e
 * qualquer outra fonte. Toque e gamepad escrevem cada um no seu
 * PadState; a GameActivity faz o merge (botoes OR, analogico max,
 * stick = o stick inteiro mais defletido -- as mesmas regras do
 * xbox_input_map) e envia o resultado por nativeSetPadState. O guest
 * ve um unico pad USB/XInput, nao importa a fonte.
 *
 * Bits de botao sao a mascara wButtons do Xbox (xinput_xbox.h);
 * indices analogicos: A=0 B=1 X=2 Y=3 BLACK=4 WHITE=5 LT=6 RT=7;
 * sticks sao -32768..32767 com Y positivo para cima (convencao Xbox;
 * o Y do MotionEvent Android e para baixo, entao quem chama inverte
 * aqui).
 *
 * Portado de PadState.kt do port MOH (branch android-port-playable):
 * mesma semantica, so mudou a lingua (o modulo do jogador e Java).
 */
public final class PadState {
    public int buttons;
    public int[] analog = new int[8];
    public int lx;
    public int ly;
    public int rx;
    public int ry;

    public PadState() {
    }

    public PadState(PadState other) {
        buttons = other.buttons;
        analog = other.analog.clone();
        lx = other.lx;
        ly = other.ly;
        rx = other.rx;
        ry = other.ry;
    }

    public void clear() {
        buttons = 0;
        for (int i = 0; i < analog.length; i++) analog[i] = 0;
        lx = 0;
        ly = 0;
        rx = 0;
        ry = 0;
    }

    public boolean isAtRest() {
        if (buttons != 0 || lx != 0 || ly != 0 || rx != 0 || ry != 0) return false;
        for (int v : analog) if (v != 0) return false;
        return true;
    }

    /** Copia profunda (o listener nao pode mutar o estado vivo). */
    public PadState copy() {
        return new PadState(this);
    }

    /** Merge de [other] neste estado, no lugar, com as regras do input_map. */
    public void mergeFrom(PadState other) {
        buttons = buttons | other.buttons;
        for (int i = 0; i < analog.length; i++) {
            analog[i] = Math.max(analog[i], other.analog[i]);
        }
        if (stickMagSq(other.lx, other.ly) > stickMagSq(lx, ly)) {
            lx = other.lx;
            ly = other.ly;
        }
        if (stickMagSq(other.rx, other.ry) > stickMagSq(rx, ry)) {
            rx = other.rx;
            ry = other.ry;
        }
    }

    private static long stickMagSq(int x, int y) {
        return (long) x * x + (long) y * y;
    }

    /**
     * Deadzone radial igual ao default do input_map (15%): dentro dela
     * o stick fica centrado; fora, o alcance e esticado para a
     * deflexao total continuar total. Retorna {x, y}.
     */
    public static float[] applyStickDeadzone(float x, float y) {
        return applyStickDeadzone(x, y, 0.15f);
    }

    public static float[] applyStickDeadzone(float x, float y, float deadzone) {
        float mag = (float) Math.sqrt(x * x + y * y);
        if (mag <= deadzone) return new float[]{0f, 0f};
        float scale = Math.min((mag - deadzone) / (1f - deadzone), 1f) / mag;
        return new float[]{x * scale, y * scale};
    }

    /** Clamp de um eixo -1..1 para o alcance int16 do Xbox. */
    public static int axisToInt16(float v) {
        if (v < -1f) v = -1f;
        if (v > 1f) v = 1f;
        return (int) (v * 32767f);
    }
}

/** Bits wButtons do Xbox (xinput_xbox.h). */
final class PadButtons {
    static final int DPAD_UP = 0x0001;
    static final int DPAD_DOWN = 0x0002;
    static final int DPAD_LEFT = 0x0004;
    static final int DPAD_RIGHT = 0x0008;
    static final int START = 0x0010;
    static final int BACK = 0x0020;
    static final int LEFT_THUMB = 0x0040;
    static final int RIGHT_THUMB = 0x0080;

    private PadButtons() {
    }
}

/** Indices do vetor analogico (A, B, X, Y, BLACK, WHITE, LT, RT). */
final class PadAnalog {
    static final int A = 0;
    static final int B = 1;
    static final int X = 2;
    static final int Y = 3;
    static final int BLACK = 4;
    static final int WHITE = 5;
    static final int LT = 6;
    static final int RT = 7;

    private PadAnalog() {
    }
}
