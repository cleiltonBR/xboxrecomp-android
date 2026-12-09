package com.example.xboxrecompplayer;

import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;

/**
 * Gamepad fisico Android -> o mesmo PadState que o overlay de toque
 * escreve. So APIs padrao do Android (KeyEvent / MotionEvent, sem
 * dependencias novas).
 *
 * O mapeamento e identidade (layout Xbox -> layout Xbox): os BUTTON_A/B/X/Y
 * do Android sao as mesmas posicoes fisicas dos botoes de face do Xbox;
 * LB/RB sao Black/White (como o xinput_device.c mapeia os shoulders no
 * PC); gatilhos sao analogicos 0..255; sticks usam a deadzone radial de
 * 15% do PadState e invertem o Y (o Y do Android e para baixo, o do
 * Xbox e para cima).
 *
 * A GameActivity chama isGamepadEvent/handleKey/handleMotion a partir
 * de onKeyDown/onKeyUp/onGenericMotionEvent, e isGamepadConnected a
 * partir de um InputManager.InputDeviceListener para esconder/mostrar
 * o overlay de toque. Com um pad fisico conectado, a entrada de toque
 * e escondida (e ignorada pelo merge da GameActivity); ao desconectar,
 * o overlay volta.
 *
 * Portado de GamepadInput.kt do port MOH (branch android-port-playable):
 * mesma semantica, so mudou a lingua. O axisDeadband nao usado do
 * original (anotado como unused la) nao foi portado.
 */
public final class GamepadInput {

    private GamepadInput() {
    }

    public static boolean isGamepadEvent(MotionEvent event) {
        return (event.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
                || (event.getSource() & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD;
    }

    public static boolean isGamepadKey(KeyEvent event) {
        return (event.getSource() & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (event.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
    }

    /** True se algum dispositivo de entrada conectado se diz gamepad/joystick. */
    public static boolean isGamepadConnected() {
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice dev = InputDevice.getDevice(id);
            if (dev != null && ((dev.getSources() & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                    || (dev.getSources() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK)) {
                return true;
            }
        }
        return false;
    }

    /** Aplica um evento de tecla do gamepad em [state]. Retorna true se era uma tecla do pad. */
    public static boolean handleKey(PadState state, KeyEvent event) {
        if (!isGamepadKey(event)) return false;
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        int value = down ? 255 : 0;
        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_BUTTON_A:
                state.analog[PadAnalog.A] = value;
                break;
            case KeyEvent.KEYCODE_BUTTON_B:
                state.analog[PadAnalog.B] = value;
                break;
            case KeyEvent.KEYCODE_BUTTON_X:
                state.analog[PadAnalog.X] = value;
                break;
            case KeyEvent.KEYCODE_BUTTON_Y:
                state.analog[PadAnalog.Y] = value;
                break;
            case KeyEvent.KEYCODE_BUTTON_L1:
                state.analog[PadAnalog.WHITE] = value;
                break;
            case KeyEvent.KEYCODE_BUTTON_R1:
                state.analog[PadAnalog.BLACK] = value;
                break;
            case KeyEvent.KEYCODE_BUTTON_L2:
                state.analog[PadAnalog.LT] = value;
                break;
            case KeyEvent.KEYCODE_BUTTON_R2:
                state.analog[PadAnalog.RT] = value;
                break;
            case KeyEvent.KEYCODE_BUTTON_START:
                setBit(state, PadButtons.START, down);
                break;
            case KeyEvent.KEYCODE_BUTTON_SELECT:
                setBit(state, PadButtons.BACK, down);
                break;
            case KeyEvent.KEYCODE_BUTTON_THUMBL:
                setBit(state, PadButtons.LEFT_THUMB, down);
                break;
            case KeyEvent.KEYCODE_BUTTON_THUMBR:
                setBit(state, PadButtons.RIGHT_THUMB, down);
                break;
            case KeyEvent.KEYCODE_DPAD_UP:
                setBit(state, PadButtons.DPAD_UP, down);
                break;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                setBit(state, PadButtons.DPAD_DOWN, down);
                break;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                setBit(state, PadButtons.DPAD_LEFT, down);
                break;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                setBit(state, PadButtons.DPAD_RIGHT, down);
                break;
            default:
                return false;
        }
        return true;
    }

    /** Aplica um evento de motion do gamepad (sticks + gatilhos analogicos) em [state]. */
    public static boolean handleMotion(PadState state, MotionEvent event) {
        if (!isGamepadEvent(event)) return false;
        float[] left = PadState.applyStickDeadzone(
                event.getAxisValue(MotionEvent.AXIS_X),
                -event.getAxisValue(MotionEvent.AXIS_Y));
        float[] right = PadState.applyStickDeadzone(
                event.getAxisValue(MotionEvent.AXIS_Z),
                -event.getAxisValue(MotionEvent.AXIS_RZ));
        state.lx = PadState.axisToInt16(left[0]);
        state.ly = PadState.axisToInt16(left[1]);
        state.rx = PadState.axisToInt16(right[0]);
        state.ry = PadState.axisToInt16(right[1]);
        // Gatilhos: eixos 0..1; aceita tambem os botoes L2/R2 acima (digital).
        state.analog[PadAnalog.LT] = Math.max(
                state.analog[PadAnalog.LT],
                (int) (clamp01(event.getAxisValue(MotionEvent.AXIS_LTRIGGER)) * 255f));
        state.analog[PadAnalog.RT] = Math.max(
                state.analog[PadAnalog.RT],
                (int) (clamp01(event.getAxisValue(MotionEvent.AXIS_RTRIGGER)) * 255f));
        return true;
    }

    private static float clamp01(float v) {
        if (v < 0f) return 0f;
        if (v > 1f) return 1f;
        return v;
    }

    private static void setBit(PadState state, int bit, boolean down) {
        state.buttons = down ? (state.buttons | bit) : (state.buttons & ~bit);
    }
}
