export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname.endsWith(".apk") || url.pathname.endsWith(".zip")) {
      const asset = await env.ASSETS.fetch(request);
      const headers = new Headers(asset.headers);
      const name = url.pathname.split("/").pop() || "NovaTV.apk";
      headers.set(
        "Content-Type",
        url.pathname.endsWith(".zip")
          ? "application/zip"
          : "application/vnd.android.package-archive"
      );
      headers.set("Content-Disposition", `attachment; filename="${name}"`);
      headers.set("Cache-Control", "public, max-age=300");
      return new Response(asset.body, { status: asset.status, headers });
    }
    return env.ASSETS.fetch(request);
  },
};
