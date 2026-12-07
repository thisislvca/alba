// Alba is in a closed test on Google Play until it gets production access. Testers join the Google Group, then opt in
// to the test, and Play offers them the app. Once the listing is public, set inBeta to false: every "Get Alba" link
// then goes to the Play listing.
export const inBeta = true;

export const playStoreUrl = import.meta.env.PUBLIC_PLAY_STORE_URL
  || 'https://play.google.com/store/apps/details?id=me.lvca.alba';
export const betaGroupUrl = 'https://groups.google.com/g/alba-photos-beta';
export const betaOptInUrl = 'https://play.google.com/apps/testing/me.lvca.alba';

/** Where every "Get Alba" link goes. */
export const getAlbaUrl = inBeta ? '/beta/' : playStoreUrl;
