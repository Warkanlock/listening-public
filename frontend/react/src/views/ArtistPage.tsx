import { useState } from "react";
import { MusicProfile, type Profile } from "../components/MusicProfile";
import { useStore } from "../store";

export function ArtistPage({ target, resetScroll, returnLabel }: {
  target: { id: number | string; title?: string };
  resetScroll: () => void;
  returnLabel: string;
}) {
  const store = useStore();
  const [cache] = useState(() => new Map<string, Profile>());
  return <div className="view artist-page">
    <MusicProfile root={{ kind: "artist", id: target.id, title: target.title }}
      cache={cache} resetScroll={resetScroll} returnTo={{ label: returnLabel, open: () => store.closeArtistPage() }} />
  </div>;
}
