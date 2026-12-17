
Installation information
=======

This template repository can be directly cloned to get you started with a new
mod. Simply create a new repository cloned from this one, by following the
instructions provided by [GitHub](https://docs.github.com/en/repositories/creating-and-managing-repositories/creating-a-repository-from-a-template).

Once you have your clone, simply open the repository in the IDE of your choice. The usual recommendation for an IDE is either IntelliJ IDEA or Eclipse.

If at any point you are missing libraries in your IDE, or you've run into problems you can
run `gradlew --refresh-dependencies` to refresh the local cache. `gradlew clean` to reset everything 
{this does not affect your code} and then start the process again.

Mapping Names:
============
By default, the MDK is configured to use the official mapping names from Mojang for methods and fields 
in the Minecraft codebase. These names are covered by a specific license. All modders should be aware of this
license. For the latest license text, refer to the mapping file itself, or the reference copy here:
https://github.com/NeoForged/NeoForm/blob/main/Mojang.md

Additional Resources: 
==========
Community Documentation: https://docs.neoforged.net/  
NeoForged Discord: https://discord.neoforged.net/


## Audio streaming

Direct MP3 URLs are read from an HTTP response stream instead of being downloaded as a complete file. SoundCloud AAC HLS is resolved through its current playback endpoint; AAC init/media fragments are downloaded and decoded before playback. A bounded PCM queue is prefilled before Minecraft receives the audio stream, so decoder work stays off the real-time mixer thread. Legacy `audio/mpegurl` is not assumed to be MP3.

Spotify URLs are resolved to track metadata and searched on SoundCloud; Spotify's protected audio stream is not accessed. Tracks for which SoundCloud exposes only encrypted media or blocks external playback are not playable.


## SoundCloud streaming update (1.0.2)

- Prefer the current AAC HLS `audio/mp4` transcoding rather than treating the legacy `audio/mpegurl` playlist as MP3.
- Refresh SoundCloud track metadata before requesting a playback URL.
- Preserve signed query parameters when resolving relative HLS playlist entries.
- Decode AAC HLS fragments with the updated JAADec dependency; direct MP3 URLs continue to use the MP3 streaming path.
- Spotify URLs still resolve by title search on SoundCloud; Spotify-protected audio is not downloaded or decoded.
