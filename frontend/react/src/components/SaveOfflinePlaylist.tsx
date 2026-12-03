import { useEffect, useRef, useState } from "react";
import { api, currentAccount } from "../api";
import { getHikes, saveHike, type HikePlan } from "../hikingStorage";
import { RoomAction } from "./RoomControls";

export function SaveOfflinePlaylist({ playlist }: { playlist: string }) {
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);
  const controller = useRef<AbortController | null>(null);
  useEffect(() => () => controller.current?.abort(), []);
  async function save() {
    if (controller.current) return;
    const request = new AbortController();
    controller.current = request;
    setBusy(true);
    const account = currentAccount();
    try {
      const stored = await getHikes(account);
      if (stored.draft && stored.draft.plan.playlist !== playlist)
        throw new Error("Resume or discard the unfinished download in Camping mode first.");
      const plan = stored.draft?.plan ?? await api<HikePlan>("/api/hiking?playlist=" + encodeURIComponent(playlist), { signal: request.signal });
      await saveHike({ account, plan, signal: request.signal, progress: count => setMessage(`Saving ${count} of ${plan.total}`) });
      setMessage(navigator.serviceWorker?.controller ? "Saved on this device" :
        "Saved for this tab. Open the room over trusted HTTPS and save there to reopen it offline.");
    } catch (error) {
      if (!request.signal.aborted) setMessage(error instanceof Error ? error.message : "Could not save the playlist.");
    } finally {
      controller.current = null;
      if (!request.signal.aborted) setBusy(false);
    }
  }
  return <><RoomAction icon="download" disabled={busy} onClick={() => void save()}>Save playlist offline</RoomAction>
    {message && <small role="status">{message}</small>}</>;
}
