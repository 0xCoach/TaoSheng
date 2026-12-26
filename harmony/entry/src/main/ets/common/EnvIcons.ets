/**
 * 环境声音 9 种细线小图标（移植原版 EnvSoundViews.drawEnvIcon）。
 * 坐标系：以 (cx, cy) 为中心、边长 side 的方格，内部按 0..1 比例换算，线宽 side*0.11，圆头圆角。
 * 这么小的尺寸只靠形状认，长按会有文字提示。
 */
export class EnvIconPainter {
  private static p(cx: number, cy: number, side: number, x: number, y: number): number[] {
    return [cx - side / 2 + x * side, cy - side / 2 + y * side];
  }

  private static ovalStroke(c: CanvasRenderingContext2D, x: number, y: number, rx: number, ry: number, fill: boolean): void {
    c.beginPath();
    c.ellipse(x, y, rx, ry, 0, 0, Math.PI * 2);
    if (fill) {
      c.fill();
    } else {
      c.stroke();
    }
  }

  private static dot(c: CanvasRenderingContext2D, x: number, y: number, r: number): void {
    c.beginPath();
    c.arc(x, y, r, 0, Math.PI * 2);
    c.fill();
  }

  private static poly(c: CanvasRenderingContext2D, pts: number[][], close: boolean): void {
    if (pts.length === 0) {
      return;
    }
    c.beginPath();
    c.moveTo(pts[0][0], pts[0][1]);
    for (let i = 1; i < pts.length; i++) {
      c.lineTo(pts[i][0], pts[i][1]);
    }
    if (close) {
      c.closePath();
    }
    c.stroke();
  }

  private static roundRect(c: CanvasRenderingContext2D, x: number, y: number, w: number, h: number, r: number): void {
    c.beginPath();
    c.moveTo(x + r, y);
    c.lineTo(x + w - r, y);
    c.quadraticCurveTo(x + w, y, x + w, y + r);
    c.lineTo(x + w, y + h - r);
    c.quadraticCurveTo(x + w, y + h, x + w - r, y + h);
    c.lineTo(x + r, y + h);
    c.quadraticCurveTo(x, y + h, x, y + h - r);
    c.lineTo(x, y + r);
    c.quadraticCurveTo(x, y, x + r, y);
    c.closePath();
    c.stroke();
  }

  static draw(c: CanvasRenderingContext2D, tag: string, color: string, cx: number, cy: number, side: number): void {
    const P = (x: number, y: number): number[] => EnvIconPainter.p(cx, cy, side, x, y);
    const lw: number = side * 0.11;
    c.save();
    c.strokeStyle = color;
    c.fillStyle = color;
    c.lineWidth = lw;
    c.lineCap = 'round';
    c.lineJoin = 'round';
    if (tag === 'Music') {
      const o = P(0.14, 0.62);
      EnvIconPainter.ovalStroke(c, o[0] + 0.18 * side, o[1] + 0.14 * side, 0.18 * side, 0.14 * side, true);
      EnvIconPainter.poly(c, [P(0.47, 0.74), P(0.47, 0.1), P(0.8, 0.3)], false);
    } else if (tag === 'Keyboard') {
      const a = P(0.04, 0.22);
      EnvIconPainter.roundRect(c, a[0], a[1], 0.92 * side, 0.56 * side, 0.12 * side);
      const kx: number[] = [0.26, 0.42, 0.58, 0.74];
      for (let i = 0; i < kx.length; i++) {
        const d = P(kx[i], 0.41);
        EnvIconPainter.dot(c, d[0], d[1], 0.05 * side);
      }
      EnvIconPainter.poly(c, [P(0.3, 0.6), P(0.7, 0.6)], false);
    } else if (tag === 'Rain') {
      // 上半弧：Compose drawArc(start=180, sweep=180) 圆心 (.5,.5) 半径 (.44,.38)
      const o = P(0.5, 0.5);
      c.beginPath();
      c.ellipse(o[0], o[1], 0.44 * side, 0.38 * side, 0, Math.PI, Math.PI * 2);
      c.stroke();
      EnvIconPainter.poly(c, [P(0.06, 0.5), P(0.94, 0.5)], false);
      EnvIconPainter.poly(c, [P(0.5, 0.5), P(0.5, 0.82)], false);
      const o2 = P(0.41, 0.82);
      c.beginPath();
      c.ellipse(o2[0], o2[1], 0.09 * side, 0.1 * side, 0, 0, Math.PI);
      c.stroke();
    } else if (tag === 'Pet') {
      const o = P(0.27, 0.5);
      EnvIconPainter.ovalStroke(c, o[0] + 0.23 * side, o[1] + 0.19 * side, 0.23 * side, 0.19 * side, true);
      const d: number[][] = [[0.2, 0.4], [0.4, 0.22], [0.6, 0.22], [0.8, 0.4]];
      for (let i = 0; i < d.length; i++) {
        const q = P(d[i][0], d[i][1]);
        EnvIconPainter.dot(c, q[0], q[1], 0.1 * side);
      }
    } else if (tag === 'Water') {
      const a = P(0.5, 0.08);
      const c1 = P(0.62, 0.26);
      const c2 = P(0.8, 0.44);
      const e = P(0.8, 0.62);
      const c3 = P(0.8, 0.8);
      const c4 = P(0.66, 0.92);
      const e2 = P(0.5, 0.92);
      const c5 = P(0.34, 0.92);
      const c6 = P(0.2, 0.8);
      const e3 = P(0.2, 0.62);
      const c7 = P(0.2, 0.44);
      const c8 = P(0.38, 0.26);
      c.beginPath();
      c.moveTo(a[0], a[1]);
      c.bezierCurveTo(c1[0], c1[1], c2[0], c2[1], e[0], e[1]);
      c.bezierCurveTo(c3[0], c3[1], c4[0], c4[1], e2[0], e2[1]);
      c.bezierCurveTo(c5[0], c5[1], c6[0], c6[1], e3[0], e3[1]);
      c.bezierCurveTo(c7[0], c7[1], c8[0], c8[1], a[0], a[1]);
      c.closePath();
      c.stroke();
    } else if (tag === 'Appliance') {
      const o = P(0.5, 0.42);
      c.beginPath();
      c.arc(o[0], o[1], 0.3 * side, 0, Math.PI * 2);
      c.stroke();
      EnvIconPainter.dot(c, o[0], o[1], 0.07 * side);
      EnvIconPainter.poly(c, [P(0.5, 0.72), P(0.5, 0.9)], false);
      EnvIconPainter.poly(c, [P(0.28, 0.9), P(0.72, 0.9)], false);
    } else if (tag === 'Footsteps') {
      const o1 = P(0.12, 0.36);
      EnvIconPainter.ovalStroke(c, o1[0] + 0.14 * side, o1[1] + 0.25 * side, 0.14 * side, 0.25 * side, true);
      const o2 = P(0.6, 0.1);
      EnvIconPainter.ovalStroke(c, o2[0] + 0.14 * side, o2[1] + 0.25 * side, 0.14 * side, 0.25 * side, true);
    } else if (tag === 'AlarmClock') {
      const o = P(0.5, 0.56);
      c.beginPath();
      c.arc(o[0], o[1], 0.32 * side, 0, Math.PI * 2);
      c.stroke();
      EnvIconPainter.poly(c, [P(0.5, 0.38), P(0.5, 0.56), P(0.64, 0.64)], false);
      EnvIconPainter.poly(c, [P(0.12, 0.26), P(0.28, 0.12)], false);
      EnvIconPainter.poly(c, [P(0.72, 0.12), P(0.88, 0.26)], false);
    } else if (tag === 'Traffic') {
      const a = P(0.04, 0.46);
      EnvIconPainter.roundRect(c, a[0], a[1], 0.92 * side, 0.28 * side, 0.08 * side);
      EnvIconPainter.poly(c, [P(0.22, 0.46), P(0.34, 0.24), P(0.66, 0.24), P(0.78, 0.46)], false);
      const w1 = P(0.28, 0.78);
      const w2 = P(0.72, 0.78);
      EnvIconPainter.dot(c, w1[0], w1[1], 0.1 * side);
      EnvIconPainter.dot(c, w2[0], w2[1], 0.1 * side);
    }
    c.restore();
  }
}
