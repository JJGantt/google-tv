# Finding something to watch, and putting it on

The aim: any Claude (a session, or the voice assistant) can look through everything available on the
account, recommend from actual watch history rather than from each service's algorithm, and put it
on the bedroom TV. This is an evolving feature; open work is in TODO.md § Watching.

Three data MCP tools (data-layer) and two TV ops:

| Tool | What it gives | Where it runs |
|---|---|---|
| `youtube` public ops | `search`, `video` (full description, chapters), `related`, `channel` (newest uploads) | anywhere: parsed from the JSON YouTube embeds in its pages |
| `youtube` account ops, API | `subscriptions`, `liked`, `playlists`, `playlist`, and the writes `like`, `unlike`, `subscribe`, `unsubscribe`, `create_playlist`, `add_to_playlist` | anywhere: the YouTube Data API over OAuth (data-layer README § YouTube) |
| `youtube` account ops, browser | `history`, `home` (account recommendations), `subscription_feed`, `watch_later` | the Pi, else the Mac, through `home_requests` |
| `catalog` | `search`, `title`, `episodes`, `popular`, `added` across Netflix, Prime Video, Apple TV+, Disney+, Hulu, Max and the rest, each offer with an Android TV deep link | anywhere: JustWatch's GraphQL API |
| `bedroom_tv` `open` | plays a YouTube URL, or opens a catalog deep link in its app | the TV's app (VOICE.md) |
| `bedroom_tv` `played` | the play log: what played on the TV, newest first, how much of each was watched | Supabase `tv_plays` (below) |

## The play log

`app/…/PlayWatcher.java` registers for the TV's media sessions (the same notification-listener grant
`now` uses) and is called back on every session added or removed, title change and play/pause. A title
that holds for 8 s is posted as `start` to the hub's `/api/tv/play`; pauses post `update` and a new
title, the session going away or the screen going off post `end`, each with `watched_s`, the furthest
position seen. The hub writes data-layer's `tv_plays` (00203), and links a play to the `open` command it
followed in the previous three minutes (status-hub `lib/tvplay.js`), which is where `url` and `video_id`
come from; a play he started himself has only the app's title and channel.

No post is dropped. Each is queued in the app's preferences, stamped with when it happened (`at`, which
the hub uses as the play's time, status-hub `lib/tvplay.js` `playTime`), and leaves the queue only once
the hub answers 200. A post still failing after about 15 s of retries stays at the head and the queue
waits, reported once as `play-held` (a `warn`), until the next post or TvLink's stream connecting again
sends it; a 400 is reported as `play-refused` and dropped. The queue holds 500, oldest dropped
(`play-dropped`, an error). Without the notification-listener grant nothing is logged, which is reported
as `plays-no-grant` at every start of the app (VOICE.md § Failures).

It records every app, whoever started it, so it is the record of what he watched in Netflix and Prime as
well as YouTube, and what keeps a pick from repeating. It cannot see his phone: what he watches there
reaches only YouTube's own `history`.

## YouTube, public

`data-layer/src/youtube.ts`. The watch, results and channel pages carry `ytInitialPlayerResponse` and
`ytInitialData` as JSON in a `<script>`. WebFetch strips scripts and truncates the 1.5MB page, so it
never sees a description or a search result. That is why this tool exists. No API key, and it works
from Fly as well as the home network.

**Transcripts are not available.** The caption URLs in the player response return an empty body, and
`youtubei/v1/get_transcript` answers FAILED_PRECONDITION. Both want a proof-of-origin token that only
YouTube's own player mints. Chapters and the description are the content signal there is.

## YouTube, the signed-in account

Subscriptions, likes and playlists come from the YouTube Data API (`data-layer/src/youtubeApi.ts`),
which needs no browser. History, home recommendations, the subscription feed and Watch Later are not in
the API, so `data-layer/src/youtubeAccount.ts` reads them through a signed-in browser, reached through
`home_requests`: the Pi's automation browser, else the Mac's on-demand profile. History covers every
device on the account, his phone included. "not signed in" means that machine's browser needs signing
back in (pi-browser README; the Mac's profile is data-layer `YT_BROWSER_PROFILE`).

## The catalog

`data-layer/src/catalog.ts`, from JustWatch's GraphQL API (`apis.justwatch.com/graphql`, the API its
own site uses, with no key). It is unofficial, so a schema change breaks it here. For each title it
gives IMDb score and votes, runtime, rating, genres, cast, seasons and episodes, and every offer:
included in a subscription, free, free with ads, rent or buy with price.

**Deep links.** JustWatch returns `deeplinkURL(platform: ANDROID_TV)`, an `intent://…#Intent;…;end`
URI. Where one lacks the app's package (Apple TV, Disney+), `SERVICES` in catalog.ts adds it. The
companion app parses it with `Intent.parseUri` (`open`), and `bin/tv open '<intent:…>'` passes it to
`am start` whole.

**Subscribed services** are app_settings `streaming_services`, a JSON array of catalog.ts `SERVICES` keys
(`["netflix", "amazonprime", …]`). `popular` and `added` default to them, and every offer on one is
marked "(his)". **Not set yet**: TODO.md § Blocked on the owner.

## What opens on the bedroom TV's own apps (tested 2026-10-30)

| Service | Deep link | Signed in on the TV | Result |
|---|---|---|---|
| YouTube | watch URL | yes | the video's page, paused; the Pi presses OK (below) |
| Prime Video | catalog `intent://watch.amazon.com/…` | yes | the title page, "Play S1 E1"; when Prime was not already running, its "Who's watching?" profile picker first (below) |
| Apple TV | catalog `intent://tv.apple.com/…` | yes, Apple TV+ (signed in 2026-11-06) | the title page; the Pi presses its Play (below). Before sign-in its button was "Accept Free Trial" |
| Netflix | catalog `intent://www.netflix.com/…` | **no** | Google's "Choose an account to continue to Netflix" sign-in sheet |
| Disney+ | catalog link | **no** | the same sign-in sheet |
| Hulu, Max, others | | not tried | |

**Prime's profile picker.** A Prime deep link that cold-starts the app stops on "Who's watching?",
even with one profile on the account, and `now` reports nothing playing. It does not time out on its
own. `key select` (OK, DPAD_CENTER) picks the highlighted profile, the last one used, and Prime carries
on into the link; with the link's `time=0` removed, a movie resumes where it was left.

The Pi presses it: every `open` or `launch` that lands in Prime, from any caller, runs `bin/tv profile
prime` once the TV is awake (data-layer `tvHome.ts`), and the result goes in the open's `outcome`. The picker has no accessibility tree (`bin/tv screen` is empty in
Prime) and logs nothing, so `profile` reads the screen: a screenshot through `tesseract` (installed on
the Pi, `tesseract-ocr`; about 35 MB and 0.6 s a look at full size, which it needs: at half size it
reads nothing off either the picker or a title page), up to 20 s, pressing OK only when the text says
"Who's watching?" or, for the picker's other layout with no heading, when every word on screen is a
profile name (`PRIME_PROFILES` in bin/tv, plus "New"), and stopping early once Prime shows a page of
other text. A profile added to the account goes in `PRIME_PROFILES`, or that layout is never passed. It
then reads the screen again and fails if the picker is still there; a failure, or a run where every
capture was blank (DRM playback captures as solid black), is logged as an error by data-http. OK is
never pressed on anything but the picker, because on a rental's title page the focused button is the
purchase.

**YouTube lands paused.** A watch URL opened into YouTube shows the video's page with the player
stopped, and nothing starts until OK is pressed. So `bin/tv check` with `play` 1 (every open's
follow-up, and `media play`) waits up to 6 s for sound from a YouTube in front, then presses OK once
and waits again; the press shows as `pressed: "select"` in the result. Six seconds, not at once,
because OK on a video that is already starting pauses it. Any other app in front gets the whole wait
with no press.

**A Cast session takes the screen back.** While a video cast from a phone is playing in YouTube,
covering YouTube makes the Cast receiver (`com.google.android.apps.mediashell`) relaunch it about a
second later, so an open lands in its app and then ends on the cast video. The app's open returns
without error either way. So every `open` whose app is known (its `app`, or the `package=` in an
`intent:` link) starts its follow-up with `bin/tv front`: 4 s on, if another app is in front, it stops
that app's playback (`cmd media_session dispatch stop`) and opens the link again over adb, then reads
the foreground again. The stop is sent only when the app in front has a media session of its own:
`dispatch stop` goes to whichever app played last, not to the app in front, so when the launcher covers
the target (it does on a wake from off) a stop would halt the video the open had just started, and the
reopen would bring it back stopped. An open that still ends with another app in front answers `ok: false` naming
both, whatever sound is coming out. Stopping the cast is the expected way past the relaunch; it has not
yet been watched working on a live cast session.

**Apple TV's title page.** An Apple TV link stops on the title's page. The page plays a trailer behind
its buttons, and the app's media session reports that as PLAYING with a position but no length, and
goes on saying PLAYING after the sound stops. `bin/tv check 1` reads the page from the app's
accessibility tree (screenshots of it are blank, DRM): the main button's label is the title, genres and
rating, then the action, comma-separated. Focus is not exposed there. With `play` (after every Apple TV
`open`, and on `media play`) it presses OK when the action is Play or Resume and nothing on the page is
sold, since OK lands on the main button and on a selling page that button is the purchase ("Accept Free
Trial" without Apple TV+, Rent or Buy on a title outside it), then looks for the page again. `now` skips
the screen read when the session reports a length, because that is the film and not the trailer.
The press is unverified: no Apple TV `open` has been watched with Apple TV+ signed in.

A sign-in sheet is backed out of with `back`. Signing in is done by the owner: credentials are never
typed or chosen by Claude.

## The Apple TV box on HDMI 1

The bedroom also has an Apple TV ("Bedroom tv", `_companion-link._tcp`).
Streaming subscriptions may live there rather than on the TV's apps. `pyatv` sees it
(`uvx --from pyatv atvscript scan`) with the Companion, AirPlay and RAOP protocols. Controlling it
(launching an app, opening a `tv.apple.com` or Netflix URL, play/pause, what is playing) needs
**one-time Companion pairing, which shows a 4-digit PIN on the Apple TV screen**. That PIN cannot be
read remotely: the Google TV's `screencap` returns nothing on an HDMI input (protected content), so
someone in the room has to read it out once. TODO.md.

An earlier pyatv controller exists on the Pi (`~/tv-dashboard/atv_control.py`, March 2026, with the
`tv-server` unit inactive). Its credentials in `~/.pyatv.conf` are for the **Living Room** Apple TV,
not the bedroom one.
