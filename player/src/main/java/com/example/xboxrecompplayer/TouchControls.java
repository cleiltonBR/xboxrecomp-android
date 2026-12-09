package com.example.xboxrecompplayer;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * TouchControls -- pad do Xbox na tela, para o jogador generico.
 *
 * Esta view so desenha os controles e converte o toque num PadState;
 * ela nao sabe nada do guest. A GameActivity encaminha o estado por
 * nativeSetPadState para a ponte nativa do pad (player_pad_set).
 *
 * Layout (retrato/paisagem, fracoes do tamanho da view; primeira
 * estimativa, ajustar no aparelho):
 * - Stick virtual esquerdo (embaixo, a esquerda): mover. Arrastar a
 *   partir da base; o knob segue o dedo, limitado ao raio da base;
 *   soltar recentraliza.
 * - Arrastar do lado direito (qualquer lugar a direita do centro, fora
 *   dos botoes): olhar. O stick direito segue o deslocamento a partir
 *   do ponto do toque.
 * - Botao FIRE: segurar = gatilho direito (atirar) E arrastar a partir
 *   do botao mira enquanto atira -- mover o ponteiro do FIRE gira o
 *   stick direito.
 * - Botoes de face A/B/X/Y (losango, embaixo a direita), D-pad (a
 *   esquerda, acima do stick, para menus), START / BACK (topo, centro),
 *   LT / RT (borda superior), LB / RB (Black / White) ao lado deles.
 *
 * Toda a arte e desenhada por codigo (circulos, retangulos com cantos,
 * rotulos de texto). Sem icones, sem arte copiada.
 * Multi-toque: cada ponteiro e seguido pelo id, entao stick + olhar +
 * atirar podem ser segurados ao mesmo tempo. Esconder esta view quando
 * um gamepad fisico esta conectado (a GameActivity faz isso); mostrar
 * de novo ao desconectar.
 *
 * Portado de TouchControls.kt do port MOH (branch android-port-playable):
 * mesma geometria e semantica, so mudou a lingua (o modulo do jogador
 * e Java). Generico: nenhum mapeamento especifico de jogo.
 */
public class TouchControls extends View {

    public interface Listener {
        void onPadState(PadState state);
    }

    private Listener listener;

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    private final PadState state = new PadState();

    // Paints (arte programatica apenas).
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint knobPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint activePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint smallTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    // Geometria, recalculada no onSizeChanged.
    private float stickBaseX;
    private float stickBaseY;
    private float stickR;
    private float knobX;
    private float knobY;
    private final Map<String, RectF> buttonRects = new HashMap<>();
    private final Map<String, String> buttonLabels = new HashMap<>();

    // Seguimento de ponteiros (id -> funcao).
    private int stickPointer = -1;
    private int lookPointer = -1;
    private float lookStartX;
    private float lookStartY;
    private int firePointer = -1;
    private float fireStartX;
    private float fireStartY;
    private float lastDownX;
    private float lastDownY;
    private final Set<String> heldButtons = new HashSet<>();
    // Ponteiro segurando um botao nomeado (FIRE segue o proprio ponteiro).
    private final Map<String, Integer> buttonPointers = new HashMap<>();

    public TouchControls(Context context) {
        super(context);
        init();
    }

    public TouchControls(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        fillPaint.setColor(Color.argb(110, 30, 30, 30));
        fillPaint.setStyle(Paint.Style.FILL);
        ringPaint.setColor(Color.argb(180, 255, 255, 255));
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(3f);
        knobPaint.setColor(Color.argb(160, 220, 220, 220));
        knobPaint.setStyle(Paint.Style.FILL);
        activePaint.setColor(Color.argb(170, 255, 210, 60));
        activePaint.setStyle(Paint.Style.FILL);
        textPaint.setColor(Color.WHITE);
        textPaint.setTextSize(42f);
        textPaint.setTextAlign(Paint.Align.CENTER);
        smallTextPaint.setColor(Color.WHITE);
        smallTextPaint.setTextSize(30f);
        smallTextPaint.setTextAlign(Paint.Align.CENTER);
        buttonLabels.put("A", "A");
        buttonLabels.put("B", "B");
        buttonLabels.put("X", "X");
        buttonLabels.put("Y", "Y");
        buttonLabels.put("START", "START");
        buttonLabels.put("BACK", "BACK");
        buttonLabels.put("LT", "LT");
        buttonLabels.put("RT", "RT");
        buttonLabels.put("LB", "LB");
        buttonLabels.put("RB", "RB");
        buttonLabels.put("FIRE", "FIRE");
        buttonLabels.put("UP", "\u25B2");
        buttonLabels.put("DOWN", "\u25BC");
        buttonLabels.put("LEFT", "\u25C0");
        buttonLabels.put("RIGHT", "\u25B6");
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        float f = Math.min(w, h);
        stickR = f * 0.16f;
        stickBaseX = w * 0.16f;
        stickBaseY = h * 0.74f;
        knobX = stickBaseX;
        knobY = stickBaseY;
        float br = f * 0.075f; // raio dos botoes de face
        float cx = w * 0.86f;
        float cy = h * 0.72f;
        circle("Y", cx, cy - br * 1.9f, br);
        circle("X", cx - br * 1.9f, cy, br);
        circle("B", cx + br * 1.9f, cy, br);
        circle("A", cx, cy + br * 1.9f, br);
        // FIRE: botao grande a direita do conjunto de face.
        circle("FIRE", w * 0.70f, h * 0.88f, br * 1.25f);
        // D-pad, lado esquerdo acima do stick.
        float dr = f * 0.055f;
        float dx = w * 0.16f;
        float dy = h * 0.38f;
        circle("UP", dx, dy - dr * 1.7f, dr);
        circle("DOWN", dx, dy + dr * 1.7f, dr);
        circle("LEFT", dx - dr * 1.7f, dy, dr);
        circle("RIGHT", dx + dr * 1.7f, dy, dr);
        // Shoulders + Start/Back ao longo do topo.
        buttonRects.put("LT", new RectF(w * 0.08f, h * 0.06f, w * 0.20f, h * 0.12f));
        buttonRects.put("LB", new RectF(w * 0.22f, h * 0.06f, w * 0.34f, h * 0.12f));
        buttonRects.put("START", new RectF(w * 0.42f, h * 0.06f, w * 0.58f, h * 0.12f));
        buttonRects.put("BACK", new RectF(w * 0.60f, h * 0.06f, w * 0.70f, h * 0.12f));
        buttonRects.put("RB", new RectF(w * 0.72f, h * 0.06f, w * 0.84f, h * 0.12f));
        buttonRects.put("RT", new RectF(w * 0.86f, h * 0.06f, w * 0.98f, h * 0.12f));
    }

    private void circle(String name, float x, float y, float r) {
        buttonRects.put(name, new RectF(x - r, y - r, x + r, y + r));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        // Base do stick de mover + knob.
        canvas.drawCircle(stickBaseX, stickBaseY, stickR, fillPaint);
        canvas.drawCircle(stickBaseX, stickBaseY, stickR, ringPaint);
        canvas.drawCircle(knobX, knobY, stickR * 0.45f, knobPaint);
        for (Map.Entry<String, RectF> entry : buttonRects.entrySet()) {
            String name = entry.getKey();
            RectF rect = entry.getValue();
            boolean active = heldButtons.contains(name);
            canvas.drawRoundRect(rect, 18f, 18f, active ? activePaint : fillPaint);
            canvas.drawRoundRect(rect, 18f, 18f, ringPaint);
            String label = buttonLabels.get(name);
            if (label == null) label = name;
            Paint paint = ("START".equals(name) || "BACK".equals(name)) ? smallTextPaint : textPaint;
            canvas.drawText(label, rect.centerX(), rect.centerY() + paint.getTextSize() * 0.35f, paint);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        int index = event.getActionIndex();
        int id = event.getPointerId(index);
        float x = event.getX(index);
        float y = event.getY(index);
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                lastDownX = x;
                lastDownY = y;
                String hit = hitButton(x, y);
                if (hit != null) {
                    pressButton(hit, id);
                } else if (stickPointer == -1
                        && dist(x, y, stickBaseX, stickBaseY) <= stickR * 1.6f) {
                    stickPointer = id;
                    updateStick(x, y);
                } else if (x > getWidth() * 0.45f) {
                    // Arrastar do lado direito = olhar (so se nao for num botao).
                    lookPointer = id;
                    lookStartX = x;
                    lookStartY = y;
                }
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                for (int i = 0; i < event.getPointerCount(); i++) {
                    int pid = event.getPointerId(i);
                    float px = event.getX(i);
                    float py = event.getY(i);
                    if (pid == stickPointer) {
                        updateStick(px, py);
                    } else if (pid == lookPointer) {
                        updateLook(px, py);
                    } else if (pid == firePointer) {
                        updateFireAim(px, py);
                    }
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (id == stickPointer) {
                    stickPointer = -1;
                    knobX = stickBaseX;
                    knobY = stickBaseY;
                    state.lx = 0;
                    state.ly = 0;
                } else if (id == lookPointer) {
                    lookPointer = -1;
                    state.rx = 0;
                    state.ry = 0;
                } else if (id == firePointer) {
                    firePointer = -1;
                    state.analog[PadAnalog.RT] = 0;
                    state.rx = 0;
                    state.ry = 0;
                }
                // Solta qualquer botao que este ponteiro segurava.
                for (String name : new HashSet<>(heldButtons)) {
                    if (buttonPointer(name) == id) releaseButton(name);
                }
                emit();
                invalidate();
                return true;
            }
            default:
                break;
        }
        emit();
        invalidate();
        return true;
    }

    private int buttonPointer(String name) {
        Integer p = buttonPointers.get(name);
        return p != null ? p : -1;
    }

    private String hitButton(float x, float y) {
        for (Map.Entry<String, RectF> entry : buttonRects.entrySet()) {
            if (entry.getValue().contains(x, y)) return entry.getKey();
        }
        return null;
    }

    private void pressButton(String name, int pointerId) {
        buttonPointers.put(name, pointerId);
        heldButtons.add(name);
        switch (name) {
            case "A":
                state.analog[PadAnalog.A] = 255;
                break;
            case "B":
                state.analog[PadAnalog.B] = 255;
                break;
            case "X":
                state.analog[PadAnalog.X] = 255;
                break;
            case "Y":
                state.analog[PadAnalog.Y] = 255;
                break;
            case "LB":
                state.analog[PadAnalog.WHITE] = 255;
                break;
            case "RB":
                state.analog[PadAnalog.BLACK] = 255;
                break;
            case "LT":
                state.analog[PadAnalog.LT] = 255;
                break;
            case "RT":
                state.analog[PadAnalog.RT] = 255;
                break;
            case "START":
                state.buttons = state.buttons | PadButtons.START;
                break;
            case "BACK":
                state.buttons = state.buttons | PadButtons.BACK;
                break;
            case "UP":
                state.buttons = state.buttons | PadButtons.DPAD_UP;
                break;
            case "DOWN":
                state.buttons = state.buttons | PadButtons.DPAD_DOWN;
                break;
            case "LEFT":
                state.buttons = state.buttons | PadButtons.DPAD_LEFT;
                break;
            case "RIGHT":
                state.buttons = state.buttons | PadButtons.DPAD_RIGHT;
                break;
            case "FIRE":
                // Segurar = atirar; o mesmo ponteiro arrastando mira enquanto atira.
                firePointer = pointerId;
                state.analog[PadAnalog.RT] = 255;
                fireStartX = lastDownX;
                fireStartY = lastDownY;
                break;
            default:
                break;
        }
    }

    private void releaseButton(String name) {
        buttonPointers.remove(name);
        heldButtons.remove(name);
        switch (name) {
            case "A":
                state.analog[PadAnalog.A] = 0;
                break;
            case "B":
                state.analog[PadAnalog.B] = 0;
                break;
            case "X":
                state.analog[PadAnalog.X] = 0;
                break;
            case "Y":
                state.analog[PadAnalog.Y] = 0;
                break;
            case "LB":
                state.analog[PadAnalog.WHITE] = 0;
                break;
            case "RB":
                state.analog[PadAnalog.BLACK] = 0;
                break;
            case "LT":
                state.analog[PadAnalog.LT] = 0;
                break;
            case "RT":
                state.analog[PadAnalog.RT] = 0;
                break;
            case "START":
                state.buttons = state.buttons & ~PadButtons.START;
                break;
            case "BACK":
                state.buttons = state.buttons & ~PadButtons.BACK;
                break;
            case "UP":
                state.buttons = state.buttons & ~PadButtons.DPAD_UP;
                break;
            case "DOWN":
                state.buttons = state.buttons & ~PadButtons.DPAD_DOWN;
                break;
            case "LEFT":
                state.buttons = state.buttons & ~PadButtons.DPAD_LEFT;
                break;
            case "RIGHT":
                state.buttons = state.buttons & ~PadButtons.DPAD_RIGHT;
                break;
            case "FIRE":
                // Tratado no ramo de pointer-up.
                break;
            default:
                break;
        }
    }

    private void updateStick(float x, float y) {
        float dx = (x - stickBaseX) / stickR;
        float dy = (y - stickBaseY) / stickR;
        float mag = (float) Math.sqrt(dx * dx + dy * dy);
        float cx;
        float cy;
        if (mag > 1f) {
            cx = dx / mag;
            cy = dy / mag;
        } else {
            cx = dx;
            cy = dy;
        }
        knobX = stickBaseX + cx * stickR;
        knobY = stickBaseY + cy * stickR;
        // O Y do toque e para baixo; o LY do Xbox e para cima.
        float[] dead = PadState.applyStickDeadzone(cx, -cy);
        state.lx = PadState.axisToInt16(dead[0]);
        state.ly = PadState.axisToInt16(dead[1]);
    }

    private void updateLook(float x, float y) {
        // O stick direito segue o deslocamento do arrastar a partir do
        // ponto do toque, limitado a ~1/4 da largura da tela.
        float range = getWidth() * 0.25f;
        float dx = clamp1((x - lookStartX) / range);
        float dy = clamp1((y - lookStartY) / range);
        float[] dead = PadState.applyStickDeadzone(dx, -dy);
        state.rx = PadState.axisToInt16(dead[0]);
        state.ry = PadState.axisToInt16(dead[1]);
    }

    private void updateFireAim(float x, float y) {
        // Arrastar a partir do FIRE: igual ao olhar, ancorado no toque do FIRE.
        float range = getWidth() * 0.25f;
        float dx = clamp1((x - fireStartX) / range);
        float dy = clamp1((y - fireStartY) / range);
        float[] dead = PadState.applyStickDeadzone(dx, -dy);
        state.rx = PadState.axisToInt16(dead[0]);
        state.ry = PadState.axisToInt16(dead[1]);
    }

    private static float clamp1(float v) {
        if (v < -1f) return -1f;
        if (v > 1f) return 1f;
        return v;
    }

    private static float dist(float x1, float y1, float x2, float y2) {
        float dx = x1 - x2;
        float dy = y1 - y2;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    private void emit() {
        // Copia: o listener nao pode mutar o estado vivo.
        if (listener != null) listener.onPadState(state.copy());
    }

    /** Chamado pela GameActivity quando o overlay e escondido (pad fisico). */
    public void releaseAll() {
        for (String name : new HashSet<>(heldButtons)) releaseButton(name);
        stickPointer = -1;
        lookPointer = -1;
        firePointer = -1;
        knobX = stickBaseX;
        knobY = stickBaseY;
        state.clear();
        emit();
        invalidate();
    }
}
