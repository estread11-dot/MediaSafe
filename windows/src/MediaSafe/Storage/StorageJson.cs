using System.Text.Json.Serialization;

namespace MediaSafe.Storage;

[JsonSourceGenerationOptions(WriteIndented = true, UseStringEnumConverter = true)]
[JsonSerializable(typeof(Secrets))]
internal sealed partial class StorageJson : JsonSerializerContext;
