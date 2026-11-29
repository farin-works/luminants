import {
  formatBytes, numberField, progressPercent, textField, type DownloadProgress,
} from './launcher';
import { t } from './i18n';

export type ProgressView = {
  percent: number | null;
  percentBasis: 'bytes' | 'files' | null;
  amount: string | null;
  files: string | null;
  stage: string;
  speed: string | null;
  remaining: string | null;
};

const nonNegative = (value: number | null): number | null =>
  value !== null && value >= 0 ? value : null;

const formatRemaining = (seconds: number): string => {
  const rounded = Math.ceil(seconds);
  if (rounded >= 3600) return `${Math.floor(rounded / 3600)} ч ${Math.floor(rounded % 3600 / 60)} мин`;
  if (rounded >= 60) return `${Math.floor(rounded / 60)} мин ${rounded % 60} с`;
  return `${rounded} с`;
};

export function progressView(progress: DownloadProgress | null): ProgressView {
  const received = nonNegative(numberField(progress, 'downloadedBytes', 'bytesDownloaded', 'downloaded_bytes', 'bytes_downloaded'));
  const total = nonNegative(numberField(progress, 'totalBytes', 'bytesTotal', 'total_bytes', 'bytes_total'));
  const completedFiles = nonNegative(numberField(progress, 'completedFiles', 'filesDone', 'completed_files'));
  const totalFiles = nonNegative(numberField(progress, 'totalFiles', 'filesTotal', 'total_files'));
  const reported = numberField(progress, 'percent', 'percentage');
  const speed = numberField(progress, 'speedBytesPerSecond', 'speedBps', 'speed_bytes_per_second');
  const eta = numberField(progress, 'etaSeconds', 'eta_seconds');
  const rawStage = textField(progress, 'stage', 'phase', 'step') ?? '';
  const bytesPercent = progressPercent(reported, received, total && total > 0 ? total : null);
  const filesPercent = completedFiles !== null && totalFiles !== null && totalFiles > 0
    ? Math.max(0, Math.min(100, 100 * completedFiles / totalFiles))
    : null;
  const stage = /extract|unpack/i.test(rawStage) && /java/i.test(rawStage) ? t.download.stage.javaExtract
    : /verif|check/i.test(rawStage) && /java/i.test(rawStage) ? t.download.stage.javaVerify
    : /java/i.test(rawStage) ? t.download.stage.java
    : /minecraft|fabric|mod/i.test(rawStage) ? t.download.stage.game
    : /verif|hash|check/i.test(rawStage) ? t.download.stage.verifying
    : /finish|complete|commit/i.test(rawStage) ? t.download.stage.finishing
    : t.download.stage.metadata;
  return {
    // File-count progress is an honest fallback when the source does not
    // publish all artifact sizes. The UI explicitly labels it as 'файлов'.
    percent: bytesPercent ?? filesPercent,
    percentBasis: bytesPercent !== null ? 'bytes' : filesPercent !== null ? 'files' : null,
    // "processed" includes checks and verified cached files; it is not
    // equivalent to the bytes fetched over the network.
    amount: received !== null && (received > 0 || total !== null && total > 0)
      ? total !== null && total > 0
        ? formatBytes(received) + ' / ' + formatBytes(total)
        : formatBytes(received) + ' · ' + t.download.unknownSize
      : null,
    files: completedFiles !== null && totalFiles !== null && totalFiles > 0
      ? completedFiles + ' / ' + totalFiles
      : null,
    stage,
    speed: speed !== null && speed > 0 ? formatBytes(speed) + '/' + t.download.second : null,
    remaining: speed !== null && speed > 0 && eta !== null && eta > 0
      ? formatRemaining(eta) : null,
  };
}
