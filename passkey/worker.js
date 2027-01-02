// Serves the one file that lets Lumora use passkeys of lumora.noctan.dev. Android reads it to check that the app
// with this package name and signing certificate belongs to the site. Nothing else is here.
const links = [{
  relation: ["delegate_permission/common.handle_all_urls", "delegate_permission/common.get_login_creds"],
  target: {
    namespace: "android_app",
    package_name: "com.aman.lumora",
    sha256_cert_fingerprints: [
      "0C:B9:3B:8B:47:C9:CE:38:99:D2:F7:A3:79:DC:B2:3A:BD:F2:F3:A6:1A:57:5A:C1:26:2F:BC:73:3A:E3:8E:7B",
    ],
  },
}];

export default {
  fetch(request) {
    if (new URL(request.url).pathname !== "/.well-known/assetlinks.json") return new Response("Not found", { status: 404 });
    return new Response(JSON.stringify(links), { headers: { "content-type": "application/json" } });
  },
};
