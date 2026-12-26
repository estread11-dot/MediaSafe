using System.Text.Json.Serialization;
using MediaSafe.Papers;

namespace MediaSafe.Storage;

[JsonSourceGenerationOptions(WriteIndented = true, UseStringEnumConverter = true)]
[JsonSerializable(typeof(Secrets))]
[JsonSerializable(typeof(PaperOffer))]
internal sealed partial class StorageJson : JsonSerializerContext;
