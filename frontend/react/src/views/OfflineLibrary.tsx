import { useEffect, useRef, useState } from "react";
import { createInputController } from "@ui-sdk/react/input";
import { accountChangedKey, time } from "../api";
import { CoverArt } from "../components/Artwork";
import { RoomAction, RoomConfirm } from "../components/RoomControls";
import { RoomIcon } from "../components/RoomIcon";
import { SearchField } from "../components/SearchField";
import { SidebarFrame } from "../components/SidebarFrame";
import { verifiedRoomAccount } from "../components/RoomLogin";
import {
  getHikes, hikeAccountKey, offlineAccount, setOfflineAccount, readHikeAudio, removeHike,
  removeSavedPlaylist, importAudioFiles, type HikePlan, type HikeTrack,
} from "../hikingStorage";
import { observeOfflinePlay, syncOfflineListens } from "../offlineListens";
import { selectPlaybackAudioSession } from "../mediaOutput";

type List = { key: string; name: string; plan: HikePlan; tracks: HikeTrack[]; active: boolean };
type Song = { list: List; track: HikeTrack };
type Queue = { songs: Song[]; index: number; play: boolean };

export function OfflineLibrary() {
  const [account] = useState(offlineAccount);
  const [lists, setLists] = useState<List[]>([]);
  const [view, setView] = useState(() => location.hash.startsWith("#saved/") ? location.hash.slice(7) : "library");
  const [query, setQuery] = useState("");
  const [search] = useState(createInputController);
  const [queue, setQueue] = useState<Queue | null>(null);
  const [ready, setReady] = useState(false);
  const [playing, setPlaying] = useState(false);
  const [position, setPosition] = useState(0);
  const [online, setOnline] = useState(false);
  const [error, setError] = useState("");
  const [invalid, setInvalid] = useState(false);
  const [removing, setRemoving] = useState<List>();
  const [importing, setImporting] = useState(false);
  const input = useRef<HTMLInputElement>(null);
  const element = useRef<HTMLAudioElement>(null);
  const reload = useRef<() => void>(() => {});
  const song = queue?.songs[queue.index];
  const selected = lists.find(list => list.key === view);
  const title = selected?.name ?? (view === "playlists" ? "My playlists" : "Library");
  const unique = new Map<string, Song>();
  const matches: Song[] = [];
  for (const list of selected ? [selected] : lists) {
    for (const track of list.tracks) {
      if (!(track.title + " " + track.artist + " " + (track.album || "")).toLowerCase().includes(query.trim().toLowerCase())) continue;
      const key = track.audio || list.key + "/" + track.id;
      if (selected || !unique.has(key)) matches.push({ list, track });
      unique.set(key, { list, track });
    }
  }

  useEffect(() => {
    let mounted = true;
    let accessInvalid = false;
    let revision = 0;
    const controller = new AbortController();
    const invalidate = () => {
      revision++;
      accessInvalid = true;
      setInvalid(true); setQueue(null); setLists([]); setRemoving(undefined);
    };
    const load = async () => {
      const current = ++revision;
      if (accessInvalid || !account) { setLists([]); return; }
      if (offlineAccount() !== account) { invalidate(); return; }
      const state = await getHikes(account);
      if (!mounted || controller.signal.aborted || revision !== current || offlineAccount() !== account) return;
      const entries: List[] = [];
      for (const hike of [...(state.shelf ?? []), ...(state.active ? [state.active] : [])]) {
        hike.plan.mixes.forEach((mix, index) => {
          if (mix.tracks.length) entries.push({ key: hike.plan.id + "/" + index, name: mix.name,
            plan: hike.plan, tracks: mix.tracks, active: hike === state.active });
        });
      }
      setLists(entries);
      setQueue(previous => {
        if (previous && entries.some(list => list.key === previous.songs[previous.index]?.list.key)) return previous;
        const first = entries[0];
        return first ? { songs: first.tracks.map(track => ({ list: first, track })), index: 0, play: false } : null;
      });
    };
    const read = () => void load().catch(() => setError("Browser storage could not open your saved music."));
    // A positive account denial invalidates local access. Loss of the network preserves it.
    async function verify() {
      if (!navigator.onLine) { setOnline(false); read(); return; }
      const probe = new AbortController();
      const cancel = () => probe.abort();
      controller.signal.addEventListener("abort", cancel, { once: true });
      const timeout = window.setTimeout(cancel, 2500);
      try {
        const response = await fetch("/api/account", { signal: probe.signal, cache: "no-store", redirect: "error" });
        if (!mounted || controller.signal.aborted) return;
        if (response.status >= 500) { setOnline(false); return; }
        const remote = response.ok ? verifiedRoomAccount(await response.json()) : "";
        if (!mounted || controller.signal.aborted) return;
        setOnline(true);
        if (account && remote !== account) {
          if (offlineAccount() === account) setOfflineAccount("");
          invalidate();
        }
      } catch { if (mounted) setOnline(false); }
      finally {
        clearTimeout(timeout);
        controller.signal.removeEventListener("abort", cancel);
        if (mounted && !controller.signal.aborted) read();
      }
    }
    const changed = (event: StorageEvent) => {
      if (!event.key || event.key === accountChangedKey || (event.key === hikeAccountKey && offlineAccount() !== account)) invalidate();
      else if (event.key === hikeAccountKey) read();
    };
    reload.current = read;
    void verify();
    const timer = window.setInterval(verify, 15000);
    window.addEventListener("online", verify); window.addEventListener("offline", verify);
    window.addEventListener("storage", changed);
    return () => {
      mounted = false; controller.abort(); clearInterval(timer);
      window.removeEventListener("online", verify); window.removeEventListener("offline", verify);
      window.removeEventListener("storage", changed);
    };
  }, [account]);

  useEffect(() => { if (!invalid) return syncOfflineListens(account); }, [account, invalid]);
  useEffect(() => {
    const audio = element.current;
    if (!audio || !song || !queue) return;
    let url = "";
    let current = true;
    const { list, track } = song;
    const stop = observeOfflinePlay(audio, account, track, !!list.plan.playlist?.startsWith("private:"),
      () => setError("Browser storage could not save this listen."));
    setPosition(0); setReady(false); setPlaying(false);
    void readHikeAudio(account, list.plan.id, track.id).then(async blob => {
      if (!current) return;
      if (!blob) throw new Error("This song is missing from browser storage. Save it again when connected.");
      url = URL.createObjectURL(blob);
      audio.src = url;
      if ("mediaSession" in navigator && "MediaMetadata" in window)
        navigator.mediaSession.metadata = new MediaMetadata({ title: track.title, artist: track.artist, album: track.album || list.name });
      setReady(true);
      if (queue.play) await audio.play();
    }).catch(failure => {
      if (current) setError(failure?.name === "NotAllowedError" ? "Press Play to start this song." : "Could not play this saved file.");
    });
    return () => {
      current = false; stop(); audio.pause(); audio.removeAttribute("src"); audio.load();
      if (url) URL.revokeObjectURL(url);
      if ("mediaSession" in navigator) navigator.mediaSession.metadata = null;
    };
  }, [account, song, queue]);

  useEffect(() => {
    const navigate = () => {
      setView(location.hash.startsWith("#saved/") ? location.hash.slice(7) : "library");
      setQuery(""); setError("");
    };
    window.addEventListener("hashchange", navigate);
    return () => window.removeEventListener("hashchange", navigate);
  }, []);
  function browse(destination: string) { location.hash = "#saved/" + destination; }
  function start(songs: Song[], index: number) {
    if (!songs[index]) return;
    setError(""); selectPlaybackAudioSession();
    if (ready && song?.list.key === songs[index].list.key && song.track.id === songs[index].track.id && !playing &&
        element.current && queue?.songs.length === songs.length && queue.songs.every((row, i) => row.track.id === songs[i].track.id && row.list.key === songs[i].list.key)) {
      void element.current.play().catch(() => setError("Could not start playback."));
    } else setQueue({ songs, index, play: true });
  }
  function step(delta: number) {
    if (queue && queue.songs[queue.index + delta]) setQueue({ ...queue, index: queue.index + delta, play: true });
  }
  function toggle() {
    const audio = element.current;
    if (!ready || !audio) return;
    if (playing) audio.pause();
    else { selectPlaybackAudioSession(); void audio.play().catch(() => setError("Could not start playback.")); }
  }
  const links = (["library", "playlists"] as const).map(key =>
    <button key={key} className={`nav-link${view === key ? " is-active" : ""}`} type="button" data-dock="true"
      aria-current={view === key ? "page" : undefined} onClick={() => browse(key)}>
      <span className="nav-icon"><RoomIcon name={key === "library" ? "library" : "playlists"} /></span>
      {key === "library" ? "Library" : "My playlists"}
    </button>);
  return <div className="app-shell">
    <SidebarFrame><div className="nav-core">{links}</div><div className="nav-overflow"><section className="nav-group">
      <h2>Your music</h2>{links}
    </section></div></SidebarFrame>
    <main className="main-area" id="room-main">
      <header className="topbar"><SearchField controller={search} value={query} onValueChange={setQuery} onSearch={() => {}} catalogSearch={false} />
        {online && <a className="quiet-button" href="#room">Back to the room</a>}
      </header>
      <div className="view collection-view">
      <section className="collection-hero"><div className="hero-copy">
        {selected && <button className="library-back icon-control" aria-label="Back to library" onClick={() => browse("library")}><RoomIcon name="back" /></button>}
        <h1>{title}</h1><div className="hero-meta">{online ? "On this device" : "Offline"} · {unique.size} {unique.size === 1 ? "song" : "songs"} saved on this device</div>
      </div><div className="hero-actions">
        <RoomAction primary icon="play" disabled={!matches.length} onClick={() => start(matches, 0)}>{selected ? "Play playlist" : "Play library"}</RoomAction>
        {account && !invalid && <RoomAction icon="add" disabled={importing} onClick={() => input.current?.click()}>Add audio files</RoomAction>}
        <input hidden ref={input} type="file" multiple accept="audio/*,.mp3,.flac,.m4a,.opus,.ogg" onChange={async event => {
          const files = Array.from(event.currentTarget.files ?? []); event.currentTarget.value = "";
          setImporting(true);
          try { await importAudioFiles(account, files); }
          catch (failure) { setError(failure instanceof Error ? failure.message : "Could not store these files."); }
          finally { setImporting(false); reload.current(); }
        }} />
        {selected && <RoomAction onClick={() => setRemoving(selected)}>Remove download</RoomAction>}
      </div></section>
      {removing && <RoomConfirm open title="Remove downloaded music?" description={removing.active
        ? "Remove this saved trip and its mixes from this browser." : "Remove this playlist’s saved audio from this browser."}
        confirmLabel="Remove download" onClose={() => setRemoving(undefined)} onConfirm={() => {
          const job = removing.active ? removeHike(account, "active", removing.plan.id) : removeSavedPlaylist(account, removing.plan.id);
          setRemoving(undefined);
          void job.then(() => { browse("library"); reload.current(); }).catch(() => setError("Could not remove this download."));
        }} />}
      {error && <p role="alert">{error}</p>}
      {!selected && !query && lists.length > 0 && <section className="playlist-shelf"><div className="section-header"><h2>Playlists</h2></div>
        <div className="playlist-cards" role="group" aria-label="Choose a mix">{lists.map(list => <button type="button" className="playlist-card" key={list.key}
          onClick={() => browse(list.key)}><span className="playlist-card-art"><CoverArt fallback={list.name[0]} /></span>
          <strong>{list.name}</strong><span>{list.tracks.length} songs</span></button>)}</div></section>}
      {!lists.length && <p>{invalid ? "No trip saved on this device." : "Add audio files or save a playlist from the room to listen here."}</p>}
      {(view !== "playlists" || query) && <section aria-label="Songs"><div className="section-header"><h2>Songs</h2></div>
        {query && !matches.length && <p>No saved songs match your search.</p>}
        {matches.map((row, index) => <div className={`track-row${song?.track === row.track && playing ? " is-playing" : ""}`} key={row.list.key + "/" + index}>
          <div className="song-cell"><span className="track-art"><CoverArt /></span><span className="song-info">
            <button className="track-title" onClick={() => start(matches, index)}>{row.track.title}</button><span className="song-byline">{row.track.artist}</span>
          </span></div><span className="album-cell">{row.track.album || "—"}</span>
          <span className="track-meta"><span className="status-pill verified">Saved</span><span className="time-cell">{row.track.duration ? time(row.track.duration) : ""}</span></span>
          <span className="row-action play"><button aria-label={`Play ${row.track.title}`} onClick={() => start(matches, index)}><RoomIcon name="play" /></button></span>
        </div>)}</section>}
      </div>
    </main>
    <footer className="player offline-player" aria-label="Audio player" data-expanded="true">
      <div className="player-track"><span className="player-cover"><CoverArt /></span><div className="player-text">
        <strong>{song?.track.title || "Nothing playing"}</strong><span>{song?.track.artist || song?.list.name || "Choose a saved song"}</span>
      </div></div>
      <div className="player-center"><div className="player-buttons">
        <button aria-label="Previous track" disabled={!queue?.index} onClick={() => step(-1)}><RoomIcon name="previous" /></button>
        <button className="player-toggle" aria-label={playing ? "Pause" : "Play"} disabled={!ready || !song} onClick={toggle}><RoomIcon name={playing ? "pause" : "play"} /></button>
        <button aria-label="Next track" disabled={!queue || queue.index + 1 >= queue.songs.length} onClick={() => step(1)}><RoomIcon name="next" /></button>
      </div><div className="timeline"><span>{time(position)}</span><input type="range" aria-label="Playback position" min="0" step="0.1"
        max={element.current?.duration || 0} value={position} disabled={!ready} onChange={e => { if (element.current) element.current.currentTime = Number(e.target.value); }} />
        <span>{time(element.current?.duration || 0)}</span></div></div>
      {song && <audio ref={element} preload="metadata" aria-label="Offline audio player"
        onTimeUpdate={e => setPosition(e.currentTarget.currentTime)} onPlaying={() => setPlaying(true)}
        onPause={() => setPlaying(false)} onEnded={() => step(1)} onError={e => { if (e.currentTarget.getAttribute("src")) setError("This browser could not decode the saved audio file."); }} />}
    </footer>
  </div>;
}
