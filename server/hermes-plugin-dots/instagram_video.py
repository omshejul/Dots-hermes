"""Send one MP4 in a DM. The pinned client only sends photos, so this mirrors its photo upload."""
import uuid

LIMIT = 25 * 1024 * 1024


def send_video(client, thread, path, reply_to):
    from igdm.client import ASBD_ID, IGError, _otid
    if path.is_symlink() or not path.is_file() or not 0 < path.stat().st_size <= LIMIT:
        raise FileNotFoundError("Instagram reply video unavailable")
    blob = path.read_bytes()
    client.bootstrap()
    t = client.tokens
    dt = t.get("fb_dtsg_full") or t["fb_dtsg"]
    query = {"__d": "www", "__user": "0", "__a": "1", "__req": "b", "__hs": t["hs"], "dpr": "1",
             "__ccg": "EXCELLENT", "__rev": t["rev"], "__hsi": t["hsi"], "__comet_req": "7", "fb_dtsg": dt,
             "jazoest": "2" + str(sum(map(ord, dt))), "lsd": t["lsd"], "__spin_r": t["rev"],
             "__spin_b": t["spin_b"], "__spin_t": t["spin_t"], "__crn": "comet.igweb.PolarisDirectInboxRoute"}
    headers = {"video_type": "FILE_ATTACHMENT", "Offset": "0", "X-Entity-Length": str(len(blob)),
               "X-Entity-Type": "video/mp4", "X-Entity-Name": "video.mp4", "X-IG-D": "www", "X-ASBD-ID": ASBD_ID,
               "Origin": "https://www.instagram.com", "Referer": f"https://www.instagram.com/direct/t/{thread}/"}
    with client.lock:
        response = client.s.post(f"https://rupload.instagram.com/messenger_video/{uuid.uuid4()}", params=query,
                                 data=blob, headers=headers, timeout=180)
    try:
        media = str(response.json().get("media_id") or "")
    except ValueError:
        media = ""
    if not media:
        raise IGError(f"DM video upload HTTP {response.status_code}", 502)
    data = client.gql("IGDirectMediaSendMutation", {
        "attachment_fbid": media, "thread_id": str(thread), "offline_threading_id": _otid(),
        "reply_to_message_id": reply_to, "forwarded_from_thread_id": None,
        "is_forwarded_from_own_message": None}, write=True)
    sent = data.get("xig_direct_media_send_with_slide_messaging_response") or {}
    if not sent.get("message_id"):
        raise IGError("video send returned no message_id", 502)
    return {"message_id": sent["message_id"]}
