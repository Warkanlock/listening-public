import { useCallback, useEffect, useId, useRef, useState } from "react";
import { api, BUSY_STATUSES, statusLabel, time, type Mp3Retry, type RequestRow } from "../api";
import { canChooseFormat, needsCopyChoice, requestStage, requestStageLabel } from "../requestState";
import { useStore } from "../store";
import { CoverArt } from "./Artwork";
import { RoomIcon } from "./RoomIcon";
import { RoomAction } from "./RoomControls";
import { LoadingStatus, SkeletonLines, Spinner } from "./StateCard";
import { TryMp3Button } from "./TryMp3Button";
import { RetryRequestButton } from "./RequestStatus";

type Target = { kind: "artist" | "album" | "release-group"; id: string | number; title?: string };
type Related = { id: string; title: string; detail?: string; year?: string };
type Release = Related & { cover?: string; listens?: number };
type LibraryAlbum = { title: string; track_id: number; cover?: string; plays?: number };
type Highlights = { tracks: Track[]; albums: Release[]; releases: Release[] };
type ReleasePage = { releases: Release[]; next_release_offset?: number | null };
type ArtistCatalog = ReleasePage & { tracks: Track[]; preview_releases?: Release[]; releases_unavailable: boolean; recordings_unavailable: boolean };
type Track = {
  track_id?: number; ready?: boolean; title: string; artist: string; album: string;
  duration: number; musicbrainz_id: string; version?: string; disc?: number; number?: string; request?: RequestRow; library_only?: boolean;
  copy_status?: "not_found" | "unavailable";
  mp3_retry?: Mp3Retry;
  listens?: number; plays?: number; cover?: string;
};
export type Profile = {
  kind: "artist" | "album"; identity?: string; title: string; artist?: string;
  artist_id?: string; detail?: string; description?: string; area?: string; year?: string; edition?: string;
  unavailable?: boolean; truncated?: boolean;
  begin_year?: string; end_year?: string; genres?: string[];
  connections?: Related[]; library_albums?: LibraryAlbum[];
  library?: { tracks: number; ready: number; albums: number };
  tracks: Track[];
};

type PlayRef = number | string;

function requestFor(track: Track, requests: RequestRow[], exactRecording = false) {
  return requests.find(item => track.track_id
    ? item.track_index === track.track_id ||
      (!exactRecording && item.status === "unavailable" && item.original_track_index === track.track_id)
    : !!track.musicbrainz_id && item.musicbrainz_id === track.musicbrainz_id) ?? track.request;
}

function playableRef(track: Track, row?: RequestRow | null): PlayRef | undefined {
  if (track.ready && track.track_id) return track.track_id;
  if (row?.status === "downloaded" && row.audio) return row.track_index || `custom-${row.id}`;
  return undefined;
}

const numberFormat = new Intl.NumberFormat();

function ProfileTrack({ track, albumQueue, rank, fromCatalog, exactRecording = fromCatalog }: {
  track: Track; albumQueue: PlayRef[]; rank?: number; fromCatalog?: boolean; exactRecording?: boolean;
}) {
  const store = useStore();
  const [submitted, setSubmitted] = useState<RequestRow | null>(null);
  const [pending, setPending] = useState(false);
  const row = requestFor(track, store.requestRows, exactRecording) ?? submitted;
  const reference = playableRef(track, row);
  const ready = reference !== undefined;
  const busy = !!row && BUSY_STATUSES.includes(row.status);
  const stage = row && requestStage(row);
  const format = stage && canChooseFormat(stage);
  const canRequest = !!track.track_id || !!track.musicbrainz_id && track.duration > 0;
  const retry = row ? row.mp3_retry : track.mp3_retry;
  const copyStatus = row?.status ?? track.copy_status;
  const stopped = !ready && copyStatus === "unavailable";
  const label = ready ? "Play" : busy && row ? requestStageLabel(row) : stage && needsCopyChoice(stage) ? "Review copies"
    : format ? "Choose format" : "Find a copy";

  async function act() {
    if (pending) return;
    if (format && row && !ready) return store.requestsSlice.chooseFormat(row);
    setPending(true);
    try {
      if (ready) {
        if (albumQueue.includes(reference)) await store.sendSession("play_album", {
          track_ids: albumQueue, track_id: reference,
        });
        else if (typeof reference === "number") await store.sendSession("play", { track_id: reference, playlist: "all" });
        else if (row) await store.sendSession("play_request", { request_id: row.id });
        return;
      }
      setSubmitted(await store.createSongRequest(track.track_id ? { track_id: track.track_id, exact_recording: exactRecording } : {
        title: track.title, artist: track.artist, album: track.album,
        duration: track.duration, musicbrainz_id: track.musicbrainz_id, version: track.version,
        exact_recording: exactRecording,
      }));
    } finally {
      setPending(false);
    }
  }

  return <li className="music-profile-track" data-ranked={rank !== undefined || undefined}>
    <span className="music-profile-track-number">{rank ?? track.number ?? (track.library_only ? "Library" : "")}</span>
    {rank !== undefined && <span className="artist-cover artist-song-cover" aria-hidden="true"><CoverArt cover={track.cover} /></span>}
    <span className="music-profile-track-copy"><strong>{track.title}</strong><small>{[rank !== undefined && !fromCatalog ? track.album : track.artist,
      fromCatalog && track.version,
      track.duration > 0 && time(track.duration),
      track.listens && `${numberFormat.format(track.listens)} listens`,
      track.plays && `${numberFormat.format(track.plays)} ${track.plays === 1 ? "play" : "plays"}`,
      !ready && (copyStatus === "not_found" || copyStatus === "unavailable") && statusLabel(copyStatus),
      fromCatalog && !ready && !row && !copyStatus && "Not downloaded"].filter(Boolean).join(" · ")}</small></span>
    {stopped ? row && <RetryRequestButton request={row} title={track.title} /> :
    !ready && !store.member && retry ? <TryMp3Button retry={retry} title={track.title} /> :
    (ready || !store.member && (canRequest || row)) && <RoomAction primary={ready} disabled={busy} aria-disabled={pending || undefined}
      aria-busy={pending} aria-label={`${label} ${track.title}${fromCatalog && track.version ? ` (${track.version})` : ""}`} onClick={() => void act()}>
      <span className="music-profile-action-label" data-pending={pending}>
        <span>{label}</span>{pending && <Spinner />}
      </span>
    </RoomAction>}
    {!ready && !store.member && !canRequest && !row && <small>Duration unavailable</small>}
  </li>;
}

function ProfileTrackPlaceholders({ ranked = false }: { ranked?: boolean }) {
  return <ol className="music-profile-tracks" aria-hidden="true">
    {Array.from({ length: 4 }, (_, index) => <li key={index} className="music-profile-track"
      data-ranked={ranked || undefined} data-loading>
      <span className="music-profile-track-number"><span className="ui-skeleton-line" /></span>
      {ranked && <span className="artist-cover artist-song-cover ui-skeleton-line" />}
      <span className="music-profile-track-copy"><SkeletonLines count={2} /></span>
      <span className="music-profile-placeholder-action ui-skeleton-line" />
    </li>)}
  </ol>;
}

function ArtistProfileLoading({ title }: { title?: string }) {
  return <div className="artist-overview">
    <header className="artist-overview-hero">
      <div className="artist-identity">
        <h1>{title || "Artist"}</h1>
        <LoadingStatus>Loading artist…</LoadingStatus>
        <div className="artist-hero-actions" aria-hidden="true">
          <span className="music-profile-placeholder-action ui-skeleton-line" />
          <span className="music-profile-placeholder-action ui-skeleton-line" />
        </div>
      </div>
      <div className="artist-library-stats artist-loading-stats" aria-hidden="true">
        {Array.from({ length: 3 }, (_, index) => <div key={index}><SkeletonLines count={2} /></div>)}
      </div>
    </header>
    <div className="artist-overview-columns" aria-hidden="true">
      <div className="artist-overview-section">
        <div className="music-profile-tracklist-head"><span className="ui-skeleton-line" /></div>
        <ProfileTrackPlaceholders ranked />
      </div>
    </div>
  </div>;
}

type ReleaseTile = {
  target: Target;
  title: string;
  detail?: string;
  year?: string;
  cover?: string;
  listens?: number;
  plays?: number;
};

function catalogTile(release: Release): ReleaseTile {
  return { ...release, target: { kind: "release-group", id: release.id, title: release.title } };
}

function libraryTile(release: LibraryAlbum): ReleaseTile {
  return { ...release, target: { kind: "album", id: release.track_id, title: release.title } };
}

function ReleaseShelf({ releases, open, id }: { releases: ReleaseTile[]; open: (target: Target) => void; id?: string }) {
  return <ul id={id} className="artist-release-shelf">{releases.map(release => (
    <li key={`${release.target.kind}:${release.target.id}`}>
      <button type="button" className="artist-release-card" onClick={() => open(release.target)}>
        <span className="artist-cover artist-release-cover" aria-hidden="true">
          <CoverArt cover={release.cover} fallback={<RoomIcon name="album" />} />
        </span>
        <strong>{release.title}</strong>
        <small>{[release.detail, release.year, release.listens && `${numberFormat.format(release.listens)} listens`,
          release.plays && `${numberFormat.format(release.plays)} ${release.plays === 1 ? "play" : "plays"}`]
          .filter(Boolean).join(" · ")}</small>
      </button>
    </li>
  ))}</ul>;
}

const RELEASE_PREVIEW_COUNT = 6;
type ReleaseDisclosure = { expanded: boolean; additional: ReleasePage | null; failed: boolean };
const collapsedReleases: ReleaseDisclosure = { expanded: false, additional: null, failed: false };

function previewReleases(releases: Release[]) {
  const album = releases.find(release => release.detail === "Album");
  const single = releases.find(release => release.detail === "Single" || release.detail === "EP");
  return [...new Set([album, single, ...releases])].filter(release => release !== undefined)
    .slice(0, RELEASE_PREVIEW_COUNT);
}

function ArtistOverview({ profile, open, releaseDisclosure, updateReleases }: {
  profile: Profile;
  open: (target: Target) => void;
  releaseDisclosure: ReleaseDisclosure;
  updateReleases: (update: (previous: ReleaseDisclosure) => ReleaseDisclosure) => void;
}) {
  const store = useStore();
  const id = useId();
  const [highlights, setHighlights] = useState<Highlights | null>(null);
  const [catalog, setCatalog] = useState<ArtistCatalog | null>(null);
  const [catalogAttempt, setCatalogAttempt] = useState(0);
  const [catalogLoading, setCatalogLoading] = useState(!!profile.identity);
  const [showCatalogSongs, setShowCatalogSongs] = useState(false);
  const [showSongs, setShowSongs] = useState(false);
  const [showLibrary, setShowLibrary] = useState(false);
  const { expanded: showReleases, additional: additionalReleases, failed: releaseLoadFailed } = releaseDisclosure;
  const releaseToggle = useRef<HTMLButtonElement>(null);
  const [playing, setPlaying] = useState(false);
  const localAlbums = profile.library_albums ?? [];
  const catalogReleases = catalog?.releases ?? [];
  const previewExtras = catalog?.preview_releases ?? [];
  const nextReleaseOffset = additionalReleases ? additionalReleases.next_release_offset : catalog?.next_release_offset;
  const canExpandReleases = catalogReleases.length > RELEASE_PREVIEW_COUNT || !!catalog?.next_release_offset;
  const allReleases = showReleases && (additionalReleases || previewExtras.length > 0)
    ? [...new Map([...previewExtras, ...catalogReleases, ...(additionalReleases?.releases ?? [])]
      .map(release => [release.id, release])).values()]
      .sort((a, b) => (b.year ?? "").localeCompare(a.year ?? "") || b.title.localeCompare(a.title))
    : catalogReleases;
  const catalogSongs = catalog?.tracks.filter(track => playableRef(track, requestFor(track, store.requestRows)) === undefined) ?? [];
  const popular = highlights?.tracks ?? [];
  const popularAlbums = highlights?.albums ?? [];
  const popularReleases = highlights?.releases ?? [];
  const topPublicRelease = popularAlbums[0] ?? popularReleases[0];
  const matchedTracks = profile.tracks;
  const showingPopular = popular.length > 0 && !showLibrary;
  const visibleTracks = showingPopular ? popular : matchedTracks;
  const ready = [...new Set(matchedTracks.flatMap(track => {
    const ref = playableRef(track, requestFor(track, store.requestRows));
    return ref === undefined ? [] : [ref];
  }))];
  const playedRelease = localAlbums.find(release => !!release.plays);
  const latestRelease = catalogReleases[0];
  const featured = topPublicRelease ? catalogTile(topPublicRelease)
    : playedRelease ? libraryTile(playedRelease)
    : latestRelease ? catalogTile(latestRelease)
    : localAlbums[0] ? libraryTile(localAlbums[0]) : null;
  const featuredHeading = topPublicRelease ? (popularAlbums.length ? "Top album" : "Top release")
    : playedRelease ? "Most played release" : latestRelease ? "From the MusicBrainz catalog" : "From your library";
  const hasLocalRanking = matchedTracks.some(track => !!track.plays);
  const songHeading = showingPopular ? "Popular songs" : hasLocalRanking ? "Most played here" : "Songs in your library";
  const library = profile.library;
  const lifespan = profile.begin_year && (profile.end_year ? `${profile.begin_year}–${profile.end_year}`
    : profile.detail === "Person" ? `Born ${profile.begin_year}`
    : profile.detail === "Group" ? `Formed ${profile.begin_year}` : profile.begin_year);
  const description = [profile.detail, profile.area, lifespan, profile.description].filter(Boolean).join(" · ");

  useEffect(() => {
    if (!profile.identity) return;
    const controller = new AbortController();
    void api<ArtistCatalog>(`/api/music-profile/artist-catalog/${profile.identity}`, { signal: controller.signal })
      .then(result => { if (!controller.signal.aborted) setCatalog(result); })
      .catch(() => {
        if (!controller.signal.aborted) setCatalog(previous => previous
          ?? { tracks: [], releases: [], releases_unavailable: true, recordings_unavailable: true });
      })
      .finally(() => { if (!controller.signal.aborted) setCatalogLoading(false); });
    return () => controller.abort();
  }, [profile.identity, catalogAttempt]);

  useEffect(() => {
    if (!showReleases || !nextReleaseOffset || !profile.identity || releaseLoadFailed) return;
    const controller = new AbortController();
    void api<ReleasePage>(
      `/api/music-profile/artist-catalog/${profile.identity}?release_offset=${nextReleaseOffset}`,
      { signal: controller.signal },
    ).then(page => {
      if (controller.signal.aborted) return;
      updateReleases(previous => ({
        ...previous,
        additional: {
          releases: [...(previous.additional?.releases ?? []), ...page.releases],
          next_release_offset: page.next_release_offset,
        },
      }));
    }).catch(() => {
      if (!controller.signal.aborted) updateReleases(previous => ({ ...previous, failed: true }));
    });
    return () => controller.abort();
  }, [showReleases, nextReleaseOffset, profile.identity, releaseLoadFailed, updateReleases]);

  useEffect(() => {
    if (!profile.identity) return;
    const controller = new AbortController();
    void api<Highlights>(`/api/music-profile/artist-highlights/${profile.identity}`, { signal: controller.signal })
      .then(result => { if (!controller.signal.aborted) setHighlights(result); })
      .catch(() => { if (!controller.signal.aborted) setHighlights({ tracks: [], albums: [], releases: [] }); });
    return () => controller.abort();
  }, [profile.identity]);

  async function playArtist() {
    if (playing) return;
    setPlaying(true);
    try {
      await store.sendSession("play_album", { track_ids: ready });
    } finally {
      setPlaying(false);
    }
  }

  return <div className="artist-overview">
    <header className="artist-overview-hero">
      <div className="artist-identity">
        <h1>{profile.title || "Artist"}</h1>
        {description && <p>{description}</p>}
        {!!profile.genres?.length && <p>{profile.genres.join(" · ")}</p>}
        {!profile.identity && !profile.unavailable && <p>No exact artist match in MusicBrainz.</p>}
        <div className="artist-hero-actions">
          {ready.length > 0 && <RoomAction primary icon={playing ? undefined : "play"}
            aria-busy={playing} aria-disabled={playing || undefined} onClick={() => void playArtist()}>
            {playing && <Spinner />}Play artist
          </RoomAction>}
          {profile.identity && <a className="room-action quiet-button" target="_blank" rel="noreferrer"
            href={`https://musicbrainz.org/artist/${profile.identity}`}>MusicBrainz <RoomIcon name="northeast" /></a>}
        </div>
      </div>
      {(library || matchedTracks.length > 0) && <dl className="artist-library-stats">
        <div><dt>Songs in your library</dt><dd>{numberFormat.format(library?.tracks ?? matchedTracks.length)}</dd></div>
        <div><dt>Ready to play</dt><dd>{numberFormat.format(library?.ready ?? ready.length)}</dd></div>
        <div><dt>Library releases</dt><dd>{numberFormat.format(library?.albums ?? localAlbums.length)}</dd></div>
      </dl>}
    </header>
    <div className="artist-overview-columns" data-featured={!!featured}>
      <section className="artist-overview-section" aria-labelledby={`${id}-songs`}>
        <header className="artist-section-head">
          <div>
            <h2 id={`${id}-songs`}>{songHeading}</h2>
            {showingPopular ? <p>Ranked by public ListenBrainz listens</p>
              : hasLocalRanking && <p>Ranked by completed plays</p>}
          </div>
          {popular.length > 0 && matchedTracks.length > 0 && <RoomAction onClick={() => {
            setShowLibrary(!showLibrary);
            setShowSongs(false);
          }}>{showLibrary ? "Show popular songs" : "Show library songs"}</RoomAction>}
        </header>
        {visibleTracks.length > 0 ? <ol className="music-profile-tracks" id={`${id}-song-list`}>
          {(showSongs ? visibleTracks : visibleTracks.slice(0, 5)).map((track, index) => <ProfileTrack
            key={`${track.musicbrainz_id || track.track_id}:${index}`} track={track}
            albumQueue={[]} rank={index + 1} exactRecording />)}
        </ol> : profile.identity && highlights === null
          ? <><LoadingStatus>Loading popular songs…</LoadingStatus><ProfileTrackPlaceholders ranked /></>
          : <p className="artist-profile-note">No songs are listed for this artist yet.</p>}
        {visibleTracks.length > 5 && <div>
          <RoomAction aria-expanded={showSongs} aria-controls={`${id}-song-list`} onClick={() => setShowSongs(!showSongs)}>
            {showSongs ? "Show fewer songs" : "Show more songs"}
          </RoomAction>
        </div>}
      </section>
      {featured && <section className="artist-overview-section artist-featured" aria-labelledby={`${id}-featured`}>
        <header className="artist-section-head">
          <h2 id={`${id}-featured`}>{featuredHeading}</h2>
        </header>
        <button type="button" className="artist-featured-release" aria-label={`Open release ${featured.title}`}
          onClick={() => open(featured.target)}>
          <span className="artist-cover" aria-hidden="true"><CoverArt cover={featured.cover} fallback={<RoomIcon name="album" />} /></span>
          <span>
            <strong>{featured.title}</strong>
            <small>{[featured.detail, featured.year, featured.plays && `${numberFormat.format(featured.plays)} ${featured.plays === 1 ? "play" : "plays"}`]
              .filter(Boolean).join(" · ")}</small>
          </span>
          <RoomIcon name="forward" />
        </button>
      </section>}
    </div>
    {popularAlbums.length > 0 && <section className="artist-overview-section" aria-labelledby={`${id}-popular-albums`}>
      <header className="artist-section-head"><div>
        <h2 id={`${id}-popular-albums`}>Popular albums</h2>
        <p>Ranked by public ListenBrainz listens</p>
      </div></header>
      <ReleaseShelf releases={popularAlbums.map(catalogTile)} open={open} />
    </section>}
    {popularReleases.length > 0 && <section className="artist-overview-section" aria-labelledby={`${id}-popular-releases`}>
      <header className="artist-section-head"><h2 id={`${id}-popular-releases`}>Other popular releases</h2></header>
      <ReleaseShelf releases={popularReleases.map(catalogTile)} open={open} />
    </section>}
    {catalogLoading && <LoadingStatus>Loading MusicBrainz catalog…</LoadingStatus>}
    {!catalogLoading && (catalog?.releases_unavailable || catalog?.recordings_unavailable) && <div className="artist-catalog-status">
      <p role="status">{catalog.releases_unavailable && catalog.recordings_unavailable
        ? "The MusicBrainz catalog is temporarily unavailable."
        : catalog.releases_unavailable ? "MusicBrainz releases are temporarily unavailable." : "MusicBrainz recordings are temporarily unavailable."}</p>
      <RoomAction onClick={() => {
        setCatalogLoading(true);
        setCatalogAttempt(attempt => attempt + 1);
      }}>Retry catalog</RoomAction>
    </div>}
    {(catalogReleases.length > 0 || canExpandReleases) && <section className="artist-overview-section" aria-labelledby={`${id}-discography`}>
      <header className="artist-section-head">
        <h2 id={`${id}-discography`}>Discography</h2>
        {canExpandReleases && <RoomAction ref={releaseToggle} aria-expanded={showReleases} aria-controls={`${id}-releases`}
          onClick={() => updateReleases(previous => ({ ...previous, expanded: !previous.expanded, failed: false }))}>
          {showReleases ? "Show fewer releases" : "Show all releases"}
        </RoomAction>}
      </header>
      {showReleases && nextReleaseOffset && (releaseLoadFailed ? <div className="artist-catalog-status">
        <p role="status">More releases couldn’t load.</p>
        <RoomAction onClick={() => {
          releaseToggle.current?.focus({ preventScroll: true });
          updateReleases(previous => ({ ...previous, failed: false }));
        }}>Retry releases</RoomAction>
      </div> : <LoadingStatus>Loading more releases…</LoadingStatus>)}
      <ReleaseShelf id={`${id}-releases`}
        releases={(showReleases ? allReleases : previewReleases([...previewExtras, ...catalogReleases])).map(catalogTile)} open={open} />
    </section>}
    {catalogSongs.length > 0 && <section className="artist-overview-section" aria-labelledby={`${id}-catalog-songs`}>
      <header className="artist-section-head"><div>
        <h2 id={`${id}-catalog-songs`}>More songs from MusicBrainz</h2>
        <p>Recordings without a playable copy in this room</p>
      </div></header>
      <ol className="music-profile-tracks" id={`${id}-catalog-list`}>
        {(showCatalogSongs ? catalogSongs : catalogSongs.slice(0, 5)).map((track, index) => <ProfileTrack
          key={track.musicbrainz_id} track={track} albumQueue={[]} rank={index + 1} fromCatalog />)}
      </ol>
      {catalogSongs.length > 5 && <div>
        <RoomAction aria-expanded={showCatalogSongs} aria-controls={`${id}-catalog-list`}
          onClick={() => setShowCatalogSongs(show => !show)}>
          {showCatalogSongs ? "Show fewer catalog songs" : "Show more catalog songs"}
        </RoomAction>
      </div>}
    </section>}
    {localAlbums.length > 0 && <section className="artist-overview-section" aria-labelledby={`${id}-library`}>
      <header className="artist-section-head"><h2 id={`${id}-library`}>Albums in your library</h2></header>
      <ReleaseShelf releases={localAlbums.map(libraryTile)} open={open} />
    </section>}
    {!!profile.connections?.length && <section className="artist-overview-section" aria-labelledby={`${id}-related`}>
      <header className="artist-section-head"><h2 id={`${id}-related`}>Bands and related artists</h2></header>
      <ul className="music-profile-releases">{profile.connections.map(artist => <li key={artist.id}>
        <button type="button" className="music-profile-link" onClick={() => open({ kind: "artist", id: artist.id, title: artist.title })}>
          {artist.title}<small>{artist.detail}</small>
        </button>
      </li>)}</ul>
    </section>}
  </div>;
}

export function MusicProfile({ root, cache, resetScroll, returnTo }: {
  root: Target;
  cache: Map<string, Profile>;
  resetScroll: () => void;
  returnTo?: { label: string; open: () => void };
}) {
  const store = useStore();
  const [trail, setTrail] = useState<Target[]>([root]);
  const navigation = useRef<HTMLButtonElement>(null);
  const [result, setResult] = useState<{ path: string; profile: Profile } | null>(null);
  const [failure, setFailure] = useState<{ path: string; message: string } | null>(null);
  const [playingAlbum, setPlayingAlbum] = useState(false);
  const [retry, setRetry] = useState(0);
  const current = trail.at(-1)!;
  const path = `/api/music-profile/${current.kind === "artist" ? "artist-page" : current.kind}/${current.id}`;
  const [releaseDisclosures, setReleaseDisclosures] = useState(() => new Map<string, ReleaseDisclosure>());
  const updateReleases = useCallback((update: (previous: ReleaseDisclosure) => ReleaseDisclosure) => {
    setReleaseDisclosures(previous => new Map(previous).set(path, update(previous.get(path) ?? collapsedReleases)));
  }, [path]);
  const fullPage = !!returnTo;
  const AlbumTitle = fullPage ? "h1" : "h2";
  const parent = trail.at(-2);
  const backLabel = parent ? parent.title || (parent.kind === "artist" ? "Artist" : "Album") : returnTo?.label;

  useEffect(() => {
    if (fullPage) navigation.current?.focus({ preventScroll: true });
  }, [path, fullPage]);
  const profile = cache.get(path) ?? (result?.path === path ? result.profile : null);
  const message = failure?.path === path ? failure.message : "";
  const albumQueue = profile?.kind === "album"
    ? profile.tracks.flatMap(track => {
        const reference = playableRef(track, requestFor(track, store.requestRows));
        return reference === undefined ? [] : [reference];
      })
    : [];

  useEffect(() => {
    if (cache.has(path)) return;
    const controller = new AbortController();
    void api<Profile>(path, { signal: controller.signal })
      .then(profile => {
        if (controller.signal.aborted) return;
        if (!profile.unavailable) cache.set(path, profile);
        setResult({ path, profile });
      })
      .catch(error => {
        if (!controller.signal.aborted) setFailure({ path, message: error instanceof Error
          ? error.message : "This music profile could not load." });
      });
    return () => controller.abort();
  }, [path, retry, cache]);

  const open = (next: Target) => {
    if (!fullPage && next.kind === "artist") {
      store.openArtistPage(next.id, next.title);
      return;
    }
    setFailure(null);
    resetScroll();
    setTrail(previous => [...previous, next]);
  };

  const reload = () => {
    setFailure(null);
    setResult(null);
    setRetry(value => value + 1);
  };

  return <section className="music-profile" aria-label="Music profile">
    {backLabel && <button ref={navigation} type="button" className="music-profile-back"
      aria-label={`Back to ${backLabel}`} title={backLabel} onClick={() => {
        if (!parent) {
          returnTo?.open();
          return;
        }
        setFailure(null);
        resetScroll();
        setTrail(previous => previous.slice(0, -1));
      }}>
      <RoomIcon name="back" /><span>{backLabel}</span>
    </button>}
    {!message && profile?.unavailable && <div className="connections-panel">
      <p role="status">MusicBrainz is temporarily unavailable. Your library matches are still here.</p>
      <RoomAction onClick={reload}>Retry MusicBrainz</RoomAction>
    </div>}
    {message ? <div className="connections-panel">
      {fullPage && <h1>{current.title || (current.kind === "artist" ? "Artist" : "Album information")}</h1>}
      <p role="alert">{message}</p>
      <RoomAction onClick={reload}>Try again</RoomAction></div>
      : !profile ? current.kind === "artist" ? <ArtistProfileLoading title={current.title} /> : <>
        <header className="music-profile-head music-profile-album-head">
          <div className="music-profile-album-details">
            <AlbumTitle>{current.title || "Album information"}</AlbumTitle>
            <LoadingStatus>Loading album…</LoadingStatus>
          </div>
          <span className="music-profile-placeholder-action ui-skeleton-line" aria-hidden="true" />
        </header>
        <section className="music-profile-section">
          <div className="music-profile-tracklist-head"><h3>Track list</h3></div>
          <ProfileTrackPlaceholders />
        </section>
      </>
      : profile.kind === "artist" ? <ArtistOverview key={path} profile={profile} open={open}
        releaseDisclosure={releaseDisclosures.get(path) ?? collapsedReleases} updateReleases={updateReleases} />
      : <>
        <header className="music-profile-head music-profile-album-head">
          <div className="music-profile-album-details">
            <AlbumTitle>{profile.title || "Album information"}</AlbumTitle>
            {profile.artist_id && <button type="button" className="music-profile-byline"
              onClick={() => open({ kind: "artist", id: profile.artist_id!, title: profile.artist })}>{profile.artist}</button>}
            <p>{[profile.artist_id ? "" : profile.artist, profile.detail, profile.year, profile.area, profile.description].filter(Boolean).join(" · ")}</p>
          </div>
          {profile.identity && <a className="room-action quiet-button" target="_blank" rel="noreferrer"
            href={`https://musicbrainz.org/${profile.edition ? "release" : "release-group"}/${profile.edition || profile.identity}`}>MusicBrainz</a>}
        </header>
        {!!profile.tracks.length && <section className="music-profile-section">
          <div className="music-profile-tracklist-head">
            <h3>Track list</h3>
            {albumQueue.length > 1 && <RoomAction primary icon={playingAlbum ? undefined : "play"}
              aria-busy={playingAlbum} aria-disabled={playingAlbum || undefined} onClick={async () => {
                if (playingAlbum) return;
                setPlayingAlbum(true);
                try {
                  await store.sendSession("play_album", { track_ids: albumQueue });
                } finally {
                  setPlayingAlbum(false);
                }
              }}>{playingAlbum && <Spinner />}Play available tracks</RoomAction>}
          </div>
          <ol className="music-profile-tracks">{profile.tracks.map((track, index) => <ProfileTrack
            key={`${track.track_id ?? track.musicbrainz_id}:${index}`} track={track} albumQueue={albumQueue} />)}</ol>
        </section>}
        {!profile.tracks.length && <p>No tracks are listed for this album yet.</p>}
        {profile.truncated && <p>MusicBrainz lists more tracks on this edition.</p>}
      </>}
  </section>;
}
