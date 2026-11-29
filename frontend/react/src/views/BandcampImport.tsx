import { useRef, useState, type FormEvent } from "react";
import { api, fileSize } from "../api";
import { RoomAction } from "../components/RoomControls";
import { RoomIcon } from "../components/RoomIcon";
import { useStore } from "../store";

const audioExtensions = new Set([".aac", ".flac", ".m4a", ".mp3"]);
const maxAudio = 1024 ** 3;

type Selection =
  | { kind: "zip"; file: File }
  | { kind: "folder"; name: string; files: File[]; size: number };

type ImportResult = { added: number; duplicates: number; skipped: number };

type State =
  | { kind: "idle" }
  | { kind: "importing" }
  | { kind: "complete"; result: ImportResult }
  | { kind: "error"; message: string };

function suffix(name: string) {
  return /\.[a-z0-9]+$/i.exec(name)?.[0].toLowerCase() || "";
}

function folderUpload(files: File[]) {
  const manifest = files.map(file => [suffix(file.name), file.size]);
  return new Blob([JSON.stringify(manifest), "\n", ...files], { type: "application/vnd.listening.audio-batch" });
}

function importResult(value: unknown): ImportResult {
  if (value && typeof value === "object" && "added" in value && "duplicates" in value && "skipped" in value
    && typeof value.added === "number" && typeof value.duplicates === "number" && typeof value.skipped === "number"
    && [value.added, value.duplicates, value.skipped].every(count => Number.isSafeInteger(count) && count >= 0))
    return { added: value.added, duplicates: value.duplicates, skipped: value.skipped };
  throw new Error("The room returned an unexpected import result. Check Owned music before trying again.");
}

export function BandcampImport() {
  const store = useStore();
  const folderPicker = useRef<HTMLInputElement>(null);
  const busy = useRef(false);
  const [selection, setSelection] = useState<Selection | null>(null);
  const [state, setState] = useState<State>({ kind: "idle" });
  const [dragging, setDragging] = useState(false);
  const running = state.kind === "importing";

  const chooseZip = (files: File[]) => {
    if (busy.current) return;
    const [file] = files;
    if (!file || files.length !== 1 || suffix(file.name) !== ".zip" || !file.size || file.size > maxAudio) {
      setSelection(null);
      setState({ kind: "error", message: "Choose one Bandcamp album ZIP up to 1 GiB." });
      return;
    }
    setSelection({ kind: "zip", file });
    setState({ kind: "idle" });
  };

  const chooseFolder = (files: File[]) => {
    if (busy.current) return;
    const audio = files.filter(file => audioExtensions.has(suffix(file.name)) && file.size > 0
      && !file.webkitRelativePath.split("/").some(part => part.startsWith(".") || part === "__MACOSX"));
    const size = audio.reduce((sum, file) => sum + file.size, 0);
    if (!audio.length || audio.length > 500 || audio.some(file => file.size > 512 * 1024 ** 2) || size > maxAudio) {
      setSelection(null);
      setState({ kind: "error", message: audio.length ? "Choose up to 500 tracks and 1 GiB of audio, with up to 512 MiB per track."
        : "No supported audio found. Choose a folder with FLAC, MP3, AAC, or ALAC files." });
      return;
    }
    audio.sort((left, right) => left.webkitRelativePath.localeCompare(right.webkitRelativePath, undefined, { numeric: true }));
    const name = audio[0].webkitRelativePath.split("/")[0] || "Selected folder";
    setSelection({ kind: "folder", name, files: audio, size });
    setState({ kind: "idle" });
  };

  const submit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!selection || busy.current) return;
    busy.current = true;
    setState({ kind: "importing" });
    try {
      const result = importResult(await api<unknown>("/api/music/import-purchase", {
        method: "POST",
        headers: { "Content-Type": selection.kind === "zip" ? "application/zip" : "application/vnd.listening.audio-batch" },
        body: selection.kind === "zip" ? selection.file : folderUpload(selection.files),
      }));
      setState({ kind: "complete", result });
      setSelection(null);
      void store.refreshOverview().catch(() => {});
    } catch (error) {
      setState({ kind: "error", message: error instanceof Error ? error.message : "Couldn’t import the album. Try again." });
    } finally {
      busy.current = false;
    }
  };

  return <section className="settings-card bandcamp-import">
    <header className="settings-card-heading">
      <h2>Bandcamp</h2>
      <a className="quiet-button" href="https://bandcamp.com/purchases" target="_blank" rel="noopener noreferrer">
        Open Bandcamp purchases <RoomIcon name="northeast" />
      </a>
    </header>
    <p>Import downloaded purchases into Owned music.</p>
    <form onSubmit={submit} aria-label="Import Bandcamp purchases" aria-busy={running}>
      <label className={`import-drop-zone${dragging ? " is-dragging" : ""}${running ? " is-disabled" : ""}`}
        onDragOver={event => {
          event.preventDefault();
          event.dataTransfer.dropEffect = running ? "none" : "copy";
          if (!running) setDragging(true);
        }}
        onDragLeave={() => setDragging(false)}
        onDrop={event => {
          event.preventDefault();
          setDragging(false);
          chooseZip(Array.from(event.dataTransfer.files));
        }}>
        <input type="file" accept=".zip,application/zip" aria-label="Choose Bandcamp ZIP" disabled={running}
          onChange={event => {
            const files = Array.from(event.currentTarget.files ?? []);
            if (files.length) chooseZip(files);
            event.currentTarget.value = "";
          }} />
        <span className="import-drop-icon" aria-hidden="true"><RoomIcon name="up" /></span>
        <span className="import-drop-copy"><strong>Drop a Bandcamp ZIP here</strong></span>
        <span className="import-browse" aria-hidden="true">Choose ZIP</span>
      </label>
      <input hidden type="file" aria-label="Pick extracted album folder" disabled={running} ref={input => {
        folderPicker.current = input;
        if (input) input.webkitdirectory = true;
      }} onChange={event => {
        const files = Array.from(event.currentTarget.files ?? []);
        if (files.length) chooseFolder(files);
        event.currentTarget.value = "";
      }} />
      <div className="settings-actions">
        <RoomAction disabled={running} onClick={() => folderPicker.current?.click()}>Choose extracted folder</RoomAction>
        <RoomAction primary type="submit" disabled={!selection || running}>Import to Owned music</RoomAction>
      </div>
      {selection && <p className="bandcamp-selection" role="status">
        {selection.kind === "zip" ? selection.file.name : `${selection.name} · ${selection.files.length} tracks`}
        {" · "}{fileSize(selection.kind === "zip" ? selection.file.size : selection.size)}
      </p>}
      <div role="status">
        {running && <p>Uploading and checking audio…</p>}
        {state.kind === "complete" && <p>
          {state.result.added ? `${state.result.added} ${state.result.added === 1 ? "track" : "tracks"} saved to Owned music.`
            : "No new tracks added."}
          {state.result.duplicates > 0 && ` Already imported: ${state.result.duplicates}.`}
          {state.result.skipped > 0 && ` Couldn’t verify: ${state.result.skipped}.`}
          {state.result.added > 0 && " New tracks appear after the library refreshes."}
        </p>}
      </div>
      {state.kind === "error" && <p role="alert">{state.message}</p>}
    </form>
  </section>;
}
