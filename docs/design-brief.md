# MozgoBolt — Design Brief

## One-line pitch

A real-time map app that lets buyers see mobile vendors (moving shops — think a mobile bakery,
food truck, ice cream van) driving nearby right now, and connect with the driver directly. Think
"Uber/Bolt's live map," but for a vendor's vehicle instead of a car you're hailing — you don't
request the vehicle to come to you, you just see where it already is and decide whether to go to
it, ping it, or wait for it to come into your area.

Primary market: Hungary, with legitimate everyday cross-border use (e.g. towns near the Slovakian
border) — nothing in the product should assume a hard national boundary.

## Who uses it

Three roles, and one person can hold more than one at once:

- **Buyer** — anyone looking for a nearby vendor. No company affiliation.
- **Vendor / driver** — someone who drives a company's vehicle during a shift. Can be a member of
  several companies at the same time (e.g. drives for two different bakeries on different days),
  but can only ever be actively driving **one vehicle** at any given moment.
- **Company admin** — a vendor with elevated permissions over one company: can manage the
  company's vehicles, its member list, and its invite code. A company can have several admins, and
  it always has at least one. Being an admin of one company doesn't affect any other company the
  same person belongs to.

## Core concepts (the glossary a designer needs)

- **Company** — a business, e.g. "FamilyFrost." Has a name, a picture (not yet built), one or
  more admins, any number of members, and owns a fleet of vehicles.
- **Invite code** — a short code an admin shares so other vendors can join the company. An admin
  can regenerate it at any time (e.g. if it leaked) — the old code stops working the instant a new
  one is issued.
- **Vehicle** — belongs to exactly one company. Has a picture, a license plate, and — while
  someone is driving it — a current driver whose contact info may (optionally) be visible to
  buyers.
- **Driving session** — a vendor "links" themselves to a specific vehicle to start a shift; this
  is the moment that vehicle appears live on the map. They "unlink" (end the session) whenever
  they're done. An admin can also force-end someone else's session (e.g. end of workday, vehicle
  taken out of service).
- **Archiving a vehicle** — an admin's way of retiring a vehicle from the active fleet (sold,
  decommissioned, added by mistake). An archived vehicle disappears from the live map and can
  never be driven again, but its history isn't deleted.

## The buyer experience

**The live map is the home screen.** It shows vehicles moving in real time, defaulting to a
radius around the buyer's current location — not the whole country. Seeing "everything,
nationwide" is a deliberate, explicit choice a buyer has to make on purpose (e.g. a toggle/filter
they turn on), never something that happens automatically or by omission — the default is always
"what's actually near me."

**Tapping a vehicle** opens its detail: picture, license plate, and — only if the driver chose to
share it — one or more ways to reach them: a phone call, WhatsApp, Viber, or Messenger. Any subset
of these may be present; a vehicle whose driver shared nothing shows none of them. There's no
single unified "contact" affordance — think of it as up to four independent optional actions
(call / WhatsApp / Viber / Messenger), each only shown when actually available.

**Pinging a vehicle** — a lightweight "I'd like to buy something" signal, a single tap, no message
composition. It reaches the driver right away if their app is open, or as a push notification if
not. It's rate-limited (a short cooldown per buyer per vehicle) so it can't be spammed — design
should account for a "you already pinged this one recently, try again in a bit" state.

**Favoriting** works at the **company** level, not the individual vehicle — a buyer favorites
"FamilyFrost," not "truck #3." (This was a deliberate call: from a buyer's perspective, it doesn't
matter which specific vehicle shows up, only that one belonging to a company they like is nearby.)

**Saved locations** — a buyer can save one or more named places (e.g. "Home," "Work") with a
radius, entirely separate from favoriting. When a favorited company's vehicle enters a saved
location's radius, the buyer gets a push notification — this is the one feature designed
specifically to work **even when the app is closed**. It won't spam: a vehicle parked continuously
inside the radius triggers one notification, not a stream of them; it only fires again after the
vehicle leaves and comes back, or after enough time has passed.

**A vehicle going offline** (driver ended their session) should be reflected on the map right
away for anyone currently looking, not just the next time they reopen the app — design this as a
live disappearance, not a stale pin lingering after the fact.

## The vendor / driver experience

- Register/log in; optionally join an existing company via an invite code, or create a new one.
- **Start driving**: pick which of the company's vehicles you're taking out, and go live. **End
  driving** whenever the shift is done. Only one active vehicle at a time, even across several
  companies.
- **Receiving a ping**: the driver learns a buyer nearby wants to buy something, along with a
  rough area — deliberately **not** the buyer's exact address or pinpoint location (their location
  is fuzzed to an approximate area, roughly a few hundred meters, before it ever reaches the
  driver). Design this as "someone's interested, roughly here" rather than a precise pin — the
  buyer's exact position is never shown to anyone.
- **Managing personal contact info**: phone number, WhatsApp, Viber, Messenger username — each one
  independently optional. For each, the driver can set it, remove it entirely, or hide it (keep
  it saved but not shown to buyers) — these are two different, separate actions per field, not one
  "delete" button. A driver might want to keep a number on file while temporarily not wanting
  buyers to see it.
- **If also an admin**: manage the company profile (rename, delete, regenerate invite code), the
  vehicle fleet (add, edit picture/plate, archive), and the member list (see everyone with their
  role, promote/demote between member and admin, remove someone).

## Cross-cutting things worth designing around

- **Everything on the map is live**, not a manual refresh — vehicles move, appear, and disappear
  in real time while a buyer is just looking at the screen.
- **Contact info is opt-in and granular** — nothing is ever required, and "hidden" is meaningfully
  different from "removed."
- **Location shown to a third party is never exact** where it doesn't need to be (a driver never
  sees a buyer's precise position) — precision is deliberately traded for privacy anywhere a
  stranger is involved.
- **Roles overlap fluidly** — the same person can be a buyer in one context and a driver/admin in
  another; the product doesn't assume a strict, permanent role split the way, say, a rider/driver
  app usually does.
- **A company always needs at least one admin** — the UI should never let the last admin demote
  or remove themselves without transferring the role first.

## Not built yet — roadmap ideas worth knowing about, not to design against yet

- A subscription/paid-tier concept has been discussed but not built: the idea is a free company
  would be capped at a small number of vehicles (e.g. two), with a paid plan required to add more.
  Nothing about billing, plan selection, or upgrade flows exists yet — flag it as a future
  consideration, not something to include in current screens.
- No image-upload UI exists yet for company pictures (only vehicle pictures are supported today).
