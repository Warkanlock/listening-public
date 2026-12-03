import { offlineId, type HikeTrack } from "./hikingStorage";

type Receipt = {
  id: string; phase: "started" | "completed" | "skipped"; track: number;
  privateQueue: boolean; recording: string; started: number; listened: number;
};

const changed = "listening-offline-receipts";
let database: Promise<IDBDatabase> | undefined;
function openLog() {
  return database ??= new Promise<IDBDatabase>((resolve, reject) => {
    const request = indexedDB.open("listening-offline-history", 1);
    request.onupgradeneeded = () => request.result.createObjectStore("receipts");
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => { database = undefined; reject(request.error); };
  });
}

async function transact<T>(mode: IDBTransactionMode, work: (store: IDBObjectStore) => IDBRequest<T>) {
  const db = await openLog();
  return new Promise<T>((resolve, reject) => {
    const tx = db.transaction("receipts", mode);
    const result = work(tx.objectStore("receipts"));
    tx.oncomplete = () => resolve(result.result);
    tx.onabort = () => reject(tx.error);
  });
}
const receiptKey = (r: Receipt) => r.id + (r.phase === "started" ? ":start" : ":end");
async function append(account: string, receipt: Receipt) {
  await transact("readwrite", store => store.put(receipt, [account, receiptKey(receipt)]));
  window.dispatchEvent(new Event(changed));
}

// A real 'playing' event starts the receipt. Pause, seek and rebuffer keep the
// same play. Each phase is immutable once written, including across tab exits.
export function observeOfflinePlay(audio: HTMLAudioElement, account: string, track: HikeTrack, privateQueue: boolean, fail: () => void) {
  let play: Receipt | undefined;
  let since: number | undefined;
  function pause() {
    if (play && since !== undefined) play.listened += (performance.now() - since) / 1000;
    since = undefined;
  }
  function start() {
    if (!play) {
      const recording = new URL(track.audio, location.origin).searchParams.get("recording");
      if (!recording) return;
      play = { id: offlineId(), privateQueue, recording, track: track.id, started: Date.now() / 1000, listened: 0, phase: "started" };
      void append(account, { ...play }).catch(fail);
    }
    since ??= performance.now();
  }
  function finish(completed: boolean) {
    pause();
    if (play) void append(account, { ...play, phase: completed ? "completed" : "skipped" }).catch(fail);
    play = undefined;
  }
  const end = () => finish(true);
  const leave = (e: PageTransitionEvent) => { if (!e.persisted) finish(false); };
  audio.addEventListener("playing", start);
  for (const event of ["pause", "waiting", "seeking"]) audio.addEventListener(event, pause);
  audio.addEventListener("ended", end);
  window.addEventListener("pagehide", leave);
  return () => {
    finish(audio.ended);
    audio.removeEventListener("playing", start);
    for (const event of ["pause", "waiting", "seeking"]) audio.removeEventListener(event, pause);
    audio.removeEventListener("ended", end);
    window.removeEventListener("pagehide", leave);
  };
}

export function syncOfflineListens(account: string) {
  let running = false;
  const controller = new AbortController();
  async function drain() {
    if (!account || running || controller.signal.aborted || !navigator.onLine) return;
    running = true;
    try {
      const scope = IDBKeyRange.bound([account], [account, []]);
      while (!controller.signal.aborted) {
        const rows: Receipt[] = await transact("readonly", store => store.getAll(scope, 32));
        if (!rows.length) return;
        const batch = rows.filter(row => row.privateQueue === rows[0].privateQueue);
        const attempt = new AbortController();
        const cancel = () => attempt.abort();
        controller.signal.addEventListener("abort", cancel, { once: true });
        const timeout = window.setTimeout(cancel, 8000);
        let result;
        try {
          const response = await fetch("/api/hiking/listens", {
            method: "POST", redirect: "error", headers: { "Content-Type": "application/json", "X-Listening-Account": account },
            body: JSON.stringify({ listens: batch, private_queue: batch[0].privateQueue }), signal: attempt.signal,
          });
          if (!response.ok) return;
          result = await response.json();
        } finally {
          clearTimeout(timeout);
          controller.signal.removeEventListener("abort", cancel);
        }
        const acknowledged = new Set([...result.accepted, ...result.duplicates, ...result.unknown]);
        const settled = batch.map(receiptKey).filter(key => acknowledged.has(key));
        if (!settled.length) return;
        await transact("readwrite", store => {
          const deletes = settled.map(key => store.delete([account, key]));
          return deletes[deletes.length - 1];
        });
      }
    } catch { /* An unacknowledged receipt remains in IndexedDB for the next attempt. */ }
    finally { running = false; }
  }
  void drain();
  const retry = window.setInterval(drain, 15000);
  window.addEventListener(changed, drain);
  window.addEventListener("online", drain);
  return () => {
    controller.abort();
    clearInterval(retry);
    window.removeEventListener(changed, drain);
    window.removeEventListener("online", drain);
  };
}
