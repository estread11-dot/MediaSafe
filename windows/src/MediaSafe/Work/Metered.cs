using System.Runtime.InteropServices;
using Windows.Networking.Connectivity;

namespace MediaSafe.Work;

/// <summary>Сеть, за которую платят по объёму: телефон вместо роутера или связь, отмеченная в Windows как лимитная.</summary>
public static class Metered
{
    public static bool IsNow
    {
        get
        {
            try
            {
                return NetworkInformation.GetInternetConnectionProfile()?.GetConnectionCost().NetworkCostType is NetworkCostType.Fixed or NetworkCostType.Variable;
            }
            catch (Exception e) when (e is COMException or InvalidOperationException)
            {
                return false;
            }
        }
    }
}
