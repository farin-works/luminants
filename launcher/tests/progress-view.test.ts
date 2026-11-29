import { describe, expect, it } from 'vitest';
import { progressView } from '../src/progress-view';

describe('отображение реальной установки', () => {
  it('объясняет объём обработанных файлов и точный процент', () => {
    const view = progressView({
      stage: 'Minecraft / Fabric', downloadedBytes: 52428800, totalBytes: 104857600,
      completedFiles: 3, totalFiles: 9, percent: 50,
    });
    expect(view.percent).toBe(50);
    expect(view.percentBasis).toBe('bytes');
    expect(view.amount).toBe('50 МБ / 100 МБ');
    expect(view.files).toBe('3 / 9');
    expect(view.stage).toContain('Fabric');
  });

  it('не выдумывает общий размер Java или файлов без метаданных', () => {
    const view = progressView({ stage: 'Java 25', downloadedBytes: 4096, totalBytes: 0 });
    expect(view.percent).toBeNull();
    expect(view.percentBasis).toBeNull();
    expect(view.amount).toContain('общий размер уточняется');
    expect(view.files).toBeNull();
  });

  it('не увеличивает процент 0.5 до 50', () => {
    expect(progressView({ percent: 0.5, downloadedBytes: 5, totalBytes: 1000 }).percent).toBe(.5);
  });
  it('показывает честный процент по количеству файлов, если один размер неизвестен', () => {
    const view = progressView({ stage: 'Minecraft / Fabric', downloadedBytes: 52428800,
      totalBytes: 0, completedFiles: 4, totalFiles: 10 });
    expect(view.percent).toBe(40);
    expect(view.percentBasis).toBe('files');
    expect(view.files).toBe('4 / 10');
    expect(view.amount).toContain('общий размер уточняется');
  });
  it('не выдаёт проверенный кэш за сетевой трафик и скрывает отсутствующие скорость/ETA', () => {
    const view = progressView({
      stage: 'Minecraft / Fabric', downloadedBytes: 104857600, totalBytes: 104857600,
      completedFiles: 10, totalFiles: 10, percent: 100,
      speedBytesPerSecond: 0, etaSeconds: 15,
    });
    expect(view.amount).toBe('100 МБ / 100 МБ');
    expect(view.speed).toBeNull();
    expect(view.remaining).toBeNull();
  });
  it('показывает только переданные backend скорость и оставшееся время', () => {
    const view = progressView({
      stage: 'Downloading Java 25', downloadedBytes: 5242880, totalBytes: 10485760,
      speedBytesPerSecond: 1048576, etaSeconds: 125,
    });
    expect(view.stage).toContain('Java');
    expect(view.percent).toBe(50);
    expect(view.speed).toBe('1 МБ/с');
    expect(view.remaining).toBe('2 мин 5 с');
  });
  it('не показывает ложные байты при распаковке Java и отбрасывает отрицательные счётчики', () => {
    const extracting = progressView({ stage: 'Extracting Java 25', downloadedBytes: 0, totalBytes: 0 });
    expect(extracting.stage).toContain('Распаковка');
    expect(extracting.amount).toBeNull();
    expect(extracting.percent).toBeNull();
    const invalid = progressView({ downloadedBytes: -40, totalBytes: -100, completedFiles: -2,
      totalFiles: 10, speedBytesPerSecond: -3, etaSeconds: 40 });
    expect(invalid.amount).toBeNull();
    expect(invalid.files).toBeNull();
    expect(invalid.percent).toBeNull();
    expect(invalid.speed).toBeNull();
    expect(invalid.remaining).toBeNull();
  });
});
