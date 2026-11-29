import { useCallback, useState } from "react";
import { MusicProfile, type Profile } from "../components/MusicProfile";
import { useStore } from "../store";

export function ArtistPage({ target, resetScroll }: {
  target: { id: number | string; title?: string };
  resetScroll: () => void;
}) {
  const store = useStore();
  const close = useCallback(() => store.closeArtistPage(), [store]);
  const [cache] = useState(() => new Map<string, Profile>());
  return <div className="view artist-page">
    <MusicProfile root={{ kind: "artist", id: target.id, title: target.title }}
      cache={cache} resetScroll={resetScroll} onBack={close} />
  </div>;
}
