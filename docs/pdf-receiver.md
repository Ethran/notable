# PDF receiver reference

Setup and a basic push are in the [readme](../readme.md#receiving-pdfs-from-a-computer).

## Behavior

The file is written as `Documents/notabledb/Received/<name>`, so a push can't touch anything else.
That folder belongs to the receiver. Changes made by other apps are checked when the page reopens.
The first push of a name imports it as a new notebook and opens it. Later pushes redraw that
notebook. To navigate on a later push, provide `page` with the PDF page number, as in a
[link](../readme.md#links). A `page` past the end of the notebook opens its last open page, or its
first page if none was open; a 200 then says how many pages there are.

## Responses

The answer is one line, and its status code says what happened:

| Code | Meaning |
|---|---|
| 200 | Written; the pages showing it on screen and the page it opens are rendered anew |
| 202 | Written. The response indicates whether the notebook import failed or a page failed to render |
| 400 | `name` missing or not a plain `.pdf` file name; `page` not a number from 1; or the upload isn't as long as its `Content-Length` |
| 401 | Wrong or missing token |
| 403 | Request from outside the listener's allowed network |
| 404 | Unknown request: an older Notable |
| 409 | A later push of the same name won; its file and page stay |
| 411, 413, 415, 422 | No `Content-Length`; larger than 200 MB; not a PDF; a PDF with no readable page |
| 503 | Setup isn't finished |
| 500 | Writing failed; the old file is kept |

A 409 can also follow a write that was replaced by a later push. `GET /` answers
`Notable <version>` without a token: when it fails, the receiver is off, Notable is in the
background, or the tablet is asleep. Like links, requests that work now keep working in later
versions, and parameters Notable doesn't know are ignored. In the query a `+` is a space, as curl
and other HTTP clients write it.

## Wi-Fi Direct

On Linux, the join commands create the `notable-direct` NetworkManager profile on a second Wi-Fi
interface, `notable0`. The second interface lets the computer keep its existing Wi-Fi connection.
The commands show how to recreate the interface after a reboot. The profile is in firewalld's
`block` zone, which refuses connections from the tablet only if firewalld runs.

If you have only one interface, replace `notable0` with its name in both commands. The computer
loses internet access while joined. The push command then can't tell the tablet's network from
another one: run it only while joined to the tablet's network, or it sends the token to whatever
answers at that address.

After suspend, some Intel cards need `nmcli radio wifi off && nmcli radio wifi on` to find the
network.

Keep Notable in the foreground while sending. The group can stay connected while the receiver is
stopped, and another app on the tablet could accept a push and its token in that interval. Apps on
the tablet that accept connections can also be reached from this network.
