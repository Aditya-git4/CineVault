const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const OWNER_UID = "owner_uid_001";
const OWNER_EMAIL = "jaiswaladitya880@gmail.com";
const ALICE_UID = "alice_uid_002";
const BOB_UID = "bob_uid_003";

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function validWatchlistPayload(uid, subjectId = "movie_101", ts = new Date(Date.now() - 2000)) {
  return {
    userId: uid,
    subjectId,
    title: "Dune: Part Two",
    posterUrl: "https://example.com/poster.jpg",
    backdropUrl: "https://example.com/backdrop.jpg",
    mediaType: "MOVIE",
    releaseYear: "2024",
    rating: 8.8,
    createdAt: ts,
    updatedAt: ts,
  };
}

function validProgressPayload(uid, subjectId = "series_202", ts = new Date(Date.now() - 2000)) {
  return {
    userId: uid,
    subjectId,
    title: "Severance",
    posterUrl: "https://example.com/poster.jpg",
    backdropUrl: "https://example.com/backdrop.jpg",
    mediaType: "SERIES",
    seasonNumber: 1,
    episodeNumber: 4,
    episodeTitle: "The You You Are",
    positionMs: 1245000,
    durationMs: 3120000,
    completed: false,
    createdAt: ts,
    updatedAt: ts,
  };
}

function validMediaPayload(ts = new Date(Date.now() - 2000)) {
  return {
    title: "Attack on Titan",
    originalTitle: "Shingeki no Kyojin",
    normalizedTitle: "attack on titan",
    alternateTitles: ["Shingeki no Kyojin", "AoT"],
    searchTokens: ["attack", "on", "titan", "shingeki", "kyojin", "anime"],
    overview: "Humanity fights for survival behind giant walls.",
    mediaType: "ANIME",
    category: "ANIME",
    releaseDate: "2013-04-07",
    releaseYear: 2013,
    originalLanguage: "ja",
    country: "JP",
    runtimeMinutes: 24,
    status: "FINISHED",
    genres: ["Action", "Drama", "Fantasy"],
    studios: ["WIT STUDIO"],
    posterUrl: "https://s4.anilist.co/file/anilistcdn/media/anime/cover/large/bx16498.jpg",
    backdropUrl: "https://s4.anilist.co/file/anilistcdn/media/anime/banner/16498.jpg",
    popularity: 98.5,
    averageRating: 8.5,
    tmdbRating: 8.7,
    anilistRating: 8.4,
    movieboxRating: 0.0,
    imdbId: "tt2560140",
    tmdbId: "1429",
    anilistId: "16498",
    movieboxId: "",
    primaryProvider: "ANILIST",
    completenessScore: 95,
    createdAt: ts,
    updatedAt: ts,
    lastSyncedAt: ts,
  };
}

function validJobPayload(uid, ts = new Date(Date.now() - 2000)) {
  return {
    provider: "ANILIST",
    category: "ANIME",
    status: "RUNNING",
    currentPage: 1,
    maxPages: 3,
    processedCount: 25,
    insertedCount: 20,
    updatedCount: 5,
    duplicateCandidateCount: 1,
    errorCount: 0,
    lastError: "",
    triggeredByUid: uid,
    createdAt: ts,
    updatedAt: ts,
  };
}

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

test("Unauthenticated guest can read public catalogue & subcollections, but CANNOT write catalogue or access admin/user collections", async () => {
  const ownerDb = testEnv
    .authenticatedContext(OWNER_UID, { email: OWNER_EMAIL, email_verified: true })
    .firestore();
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const ts = new Date(Date.now() - 2000);

  // Seed one public catalogue title + subcollections + external_ids as owner
  const mediaRef = ownerDb.collection("media").doc("media_aot");
  await assertSucceeds(mediaRef.set(validMediaPayload(ts)));
  await assertSucceeds(
    mediaRef.collection("credits").doc("cred_1").set({
      name: "Eren Yeager",
      role: "CHARACTER",
      characterOrJob: "Main",
      profileUrl: "https://example.com/eren.jpg",
      provider: "ANILIST",
      orderIndex: 0,
      updatedAt: ts,
    })
  );
  await assertSucceeds(
    mediaRef.collection("seasons").doc("s1").set({
      seasonNumber: 1,
      title: "Season 1",
      overview: "First season",
      posterUrl: "https://example.com/s1.jpg",
      episodeCount: 25,
      airDate: "2013-04-07",
      updatedAt: ts,
    })
  );
  await assertSucceeds(
    mediaRef.collection("episodes").doc("s1_e1").set({
      seasonNumber: 1,
      episodeNumber: 1,
      title: "To You, in 2000 Years",
      overview: "Fall of Shiganshina",
      thumbnailUrl: "https://example.com/e1.jpg",
      runtimeMinutes: 24,
      airDate: "2013-04-07",
      updatedAt: ts,
    })
  );
  await assertSucceeds(
    ownerDb.collection("external_ids").doc("anilist_anime_16498").set({
      mediaId: "media_aot",
      provider: "ANILIST",
      externalId: "16498",
      mediaType: "ANIME",
      updatedAt: ts,
    })
  );

  // Guest CAN read public catalogue & subcollections
  await assertSucceeds(unauthDb.collection("media").get());
  await assertSucceeds(unauthDb.collection("media").doc("media_aot").get());
  await assertSucceeds(unauthDb.collection("media").doc("media_aot").collection("credits").get());
  await assertSucceeds(unauthDb.collection("media").doc("media_aot").collection("seasons").get());
  await assertSucceeds(unauthDb.collection("media").doc("media_aot").collection("episodes").get());
  await assertSucceeds(unauthDb.collection("media").doc("media_aot").collection("images").get());
  await assertSucceeds(unauthDb.collection("external_ids").doc("anilist_anime_16498").get());
  await assertSucceeds(unauthDb.collection("genres").get());

  // Guest CANNOT write or delete public catalogue or external_ids
  await assertFails(unauthDb.collection("media").doc("media_guest").set(validMediaPayload(ts)));
  await assertFails(unauthDb.collection("media").doc("media_aot").delete());
  await assertFails(unauthDb.collection("media").doc("media_aot").collection("credits").doc("c_bad").set({
    name: "Hacker", role: "CAST", characterOrJob: "", profileUrl: "", provider: "TMDB", orderIndex: 0, updatedAt: ts,
  }));
  await assertFails(unauthDb.collection("external_ids").doc("tmdb_movie_1").set({
    mediaId: "media_aot", provider: "TMDB", externalId: "1", mediaType: "MOVIE", updatedAt: ts,
  }));

  // Guest CANNOT read or write admin/ingestion collections
  await assertFails(unauthDb.collection("ingestion_jobs").get());
  await assertFails(unauthDb.collection("ingestion_jobs").doc("job_guest").set(validJobPayload("guest")));
  await assertFails(unauthDb.collection("ingestion_state").get());
  await assertFails(unauthDb.collection("duplicate_candidates").get());

  // Guest CANNOT read or write any user private collections
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).collection("watchlist").get());
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).collection("watchlist").doc("movie_101").set(validWatchlistPayload(ALICE_UID, "movie_101", ts)));
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).collection("watchProgress").get());
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).collection("favorites").get());
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).collection("reviews").get());
});

test("Email spoofing test: unverified owner email is rejected from admin catalogue & ingestion writes", async () => {
  const spoofDb = testEnv
    .authenticatedContext("spoof_uid", { email: OWNER_EMAIL, email_verified: false })
    .firestore();

  await assertFails(spoofDb.collection("media").doc("media_aot").set(validMediaPayload()));
  await assertFails(spoofDb.collection("ingestion_jobs").doc("job_1").set(validJobPayload("spoof_uid")));
  await assertFails(spoofDb.collection("ingestion_jobs").get());
});

test("Verified owner can write canonical media, subcollections, external_ids, and ingestion jobs; regular user can only read media", async () => {
  const ownerDb = testEnv
    .authenticatedContext(OWNER_UID, { email: OWNER_EMAIL, email_verified: true })
    .firestore();
  const aliceDb = testEnv
    .authenticatedContext(ALICE_UID, { email: "alice@example.com", email_verified: true })
    .firestore();

  const mediaRef = ownerDb.collection("media").doc("media_aot");
  await assertSucceeds(mediaRef.set(validMediaPayload()));
  await assertSucceeds(
    mediaRef.collection("credits").doc("cred_1").set({
      name: "Eren Yeager",
      role: "CHARACTER",
      characterOrJob: "Main",
      profileUrl: "https://example.com/eren.jpg",
      provider: "ANILIST",
      orderIndex: 0,
      updatedAt: new Date(Date.now() - 1000),
    })
  );
  await assertSucceeds(
    ownerDb.collection("external_ids").doc("anilist_16498").set({
      mediaId: "media_aot",
      provider: "ANILIST",
      externalId: "16498",
      mediaType: "ANIME",
      updatedAt: new Date(Date.now() - 1000),
    })
  );
  await assertSucceeds(
    ownerDb.collection("ingestion_jobs").doc("job_001").set(validJobPayload(OWNER_UID))
  );
  await assertSucceeds(
    ownerDb.collection("ingestion_jobs").doc("job_001").collection("logs").doc("log_1").set({
      level: "INFO",
      message: "Synced page 1",
      page: 1,
      createdAt: new Date(Date.now() - 1000),
    })
  );

  // Regular signed-in user can read catalogue & credits, CANNOT write media or read/write ingestion_jobs
  await assertSucceeds(aliceDb.collection("media").get());
  await assertSucceeds(aliceDb.collection("media").doc("media_aot").collection("credits").get());
  await assertFails(aliceDb.collection("media").doc("media_other").set(validMediaPayload()));
  await assertFails(aliceDb.collection("ingestion_jobs").get());
  await assertFails(aliceDb.collection("ingestion_state").get());
  await assertFails(aliceDb.collection("duplicate_candidates").get());
});

test("User private collections: watchlist, watchProgress, favorites, and reviews enforce owner isolation and schema bounds", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const ts = new Date(Date.now() - 2000);

  // Existing watchlist & watchProgress remain 100% compatible (plus ANIME mediaType)
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("watchlist").doc("movie_101").set(validWatchlistPayload(ALICE_UID))
  );
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("watchProgress").doc("series_202_s1_e4").set(validProgressPayload(ALICE_UID))
  );

  // New favorites & personal reviews
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("favorites").doc("media_aot").set({
      userId: ALICE_UID,
      mediaId: "media_aot",
      title: "Attack on Titan",
      posterUrl: "https://example.com/aot.jpg",
      backdropUrl: "https://example.com/aot_bg.jpg",
      mediaType: "ANIME",
      releaseYear: "2013",
      rating: 8.5,
      createdAt: ts,
      updatedAt: ts,
    })
  );
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("reviews").doc("media_aot").set({
      userId: ALICE_UID,
      mediaId: "media_aot",
      title: "Attack on Titan",
      posterUrl: "https://example.com/aot.jpg",
      mediaType: "ANIME",
      personalRating: 9.5,
      note: "Masterpiece finale.",
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Invalid personal rating (> 10) rejected
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("reviews").doc("media_bad").set({
      userId: ALICE_UID,
      mediaId: "media_bad",
      title: "Bad Rating",
      posterUrl: "",
      mediaType: "MOVIE",
      personalRating: 11,
      note: "",
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Cross-user access denied
  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("favorites").get());
  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("reviews").get());
  await assertFails(bobDb.collection("users").doc(ALICE_UID).collection("watchlist").get());
});
