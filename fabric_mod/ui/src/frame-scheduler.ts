/** A RAF-aligned fixed-rate gate. Animation advances by wall-clock time, not
 * by the number of callbacks delivered by the browser. */
export class FrameScheduler {
  private lastSample: number | undefined;
  private lastRender: number | undefined;
  private budget = 0;
  private previousRate = 0;

  reset(): void {
    this.lastSample = undefined;
    this.lastRender = undefined;
    this.budget = 0;
    this.previousRate = 0;
  }

  step(now: number, requestedFps: number): {render: boolean; delta: number} {
    if (!Number.isFinite(now)) return {render: false, delta: 0};
    const fps = Number.isFinite(requestedFps) ? Math.max(1, Math.min(240, requestedFps)) : 60;
    const interval = 1000 / fps;
    if (this.lastSample === undefined || this.previousRate !== fps) {
      this.lastSample = now;
      this.lastRender = now;
      this.previousRate = fps;
      this.budget = 0;
      return {render: true, delta: 0};
    }
    const elapsed = Math.max(0, now - this.lastSample);
    this.lastSample = now;
    if (elapsed > 250) {
      // A hidden tab or stalled browser should resume with one frame, not a
      // burst of delayed animation updates.
      this.budget = 0;
      this.lastRender = now;
      return {render: true, delta: 0};
    }
    this.budget += elapsed;
    // RAF timestamps are rounded: a small tolerance prevents 59.94/60 Hz
    // displays from systematically rendering every other refresh.
    if (this.budget + Math.min(0.35, interval * 0.02) < interval)
      return {render: false, delta: 0};
    this.budget = Math.max(0, this.budget - Math.floor((this.budget + Math.min(0.35, interval * 0.02)) / interval) * interval);
    const delta = Math.min(0.1, Math.max(0, now - (this.lastRender ?? now)) / 1000);
    this.lastRender = now;
    return {render: true, delta};
  }
}
