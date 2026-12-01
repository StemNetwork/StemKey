import { receiveWebsite } from "./website.js";

chrome.action.onClicked.addListener(() => chrome.tabs.create({ url: chrome.runtime.getURL("index.html") }));

chrome.runtime.onMessageExternal.addListener((message, sender, respond) => {
    receiveWebsite(message, sender).then(
        result => respond(result),
        error => respond({ error: error.message || "The wallet request could not be completed." }),
    );
    return true;
});
