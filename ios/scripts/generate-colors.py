"""Writes the color sets in Assets.xcassets and checks contrast. Edit the table, run: python3 ios/scripts/generate-colors.py"""
import json,os
R=os.path.join(os.path.dirname(os.path.abspath(__file__)),"..","SimBridge","Resources","Assets.xcassets")
# name: light, dark, light-HC, dark-HC
C={
"AccentColor":("0B0B0B","FFFFFF","000000","FFFFFF"),
"BrandFill":("0B0B0B","FFFFFF","000000","FFFFFF"),
"BrandFillEnd":("2E2E2E","DCDCDC","000000","FFFFFF"),
"BrandSoft":("ECECEC","242424","E0E0E0","333333"),
"OnBrand":("FFFFFF","0B0B0B","FFFFFF","000000"),
"Background":("FFFFFF","000000","FFFFFF","000000"),
"GroupedBackground":("F2F2F2","000000","F2F2F2","000000"),
"Surface":("FFFFFF","1C1C1C","FFFFFF","222222"),
"SurfaceMuted":("E9E9E9","2C2C2C","DEDEDE","363636"),
"Stroke":("DEDEDE","303030","8A8A8A","7C7C7C"),
"TextPrimary":("0B0B0B","F7F7F7","000000","FFFFFF"),
"TextSecondary":("636363","A6A6A6","383838","D0D0D0"),
"TextTertiary":("676767","9A9A9A","454545","BDBDBD"),
"Success":("0A7043","43D17F","075530","6BE39D"),
"Warning":("8A5200","FFB648","663C00","FFCB7D"),
"Danger":("C4222C","FF6A66","9C1620","FF918D"),
"CallGreen":("1C9A45","22A44C","0B652F","167A3D"),
"DangerFill":("CF2832","D33038","A81A24","B8232C"),
"IconTile":("3A3A3A","4A4A4A","1C1C1C","5A5A5A"),
"SidebarChoice":("0B0B0B","737373","000000","6B6B6B"),
"KeypadKey":("E4E4E4","333333","D4D4D4","474747"),
"BubbleIncoming":("E9E9E9","262626","E2E2E2","2C2C2C"),
}
def comp(h):return {"red":"0x"+h[0:2],"green":"0x"+h[2:4],"blue":"0x"+h[4:6],"alpha":"1.000"}
def lum(h):
    v=[int(h[i:i+2],16)/255 for i in(0,2,4)]
    v=[x/12.92 if x<=.03928 else((x+.055)/1.055)**2.4 for x in v]
    return .2126*v[0]+.7152*v[1]+.0722*v[2]
def cr(a,b):
    a,b=lum(a),lum(b);return (max(a,b)+.05)/(min(a,b)+.05)
for n,v in C.items():
    p=f"{R}/{n}.colorset" if n=="AccentColor" else f"{R}/Colors/{n}.colorset"
    os.makedirs(p,exist_ok=True)
    aps=[None,[("luminosity","dark")],[("contrast","high")],[("luminosity","dark"),("contrast","high")]]
    cols=[]
    for h,a in zip(v,aps):
        e={"idiom":"universal","color":{"color-space":"srgb","components":comp(h)}}
        if a:e["appearances"]=[{"appearance":x,"value":y} for x,y in a]
        cols.append(e)
    json.dump({"colors":cols,"info":{"author":"xcode","version":1}},open(p+"/Contents.json","w"),indent=2)
modes=["light","dark","light-HC","dark-HC"]
pairs=[("TextPrimary","Surface",7),("TextSecondary","Background",4.5),("TextSecondary","GroupedBackground",4.5),("TextSecondary","Surface",4.5),("TextSecondary","SurfaceMuted",4.5),("TextTertiary","Background",4.5),("TextTertiary","GroupedBackground",4.5),("TextTertiary","Surface",4.5),("TextTertiary","SurfaceMuted",4.5),("OnBrand","BrandFill",7),("OnBrand","BrandFillEnd",7),("TextPrimary","BubbleIncoming",7),("TextSecondary","BubbleIncoming",4.5),("Success","Surface",4.5),("Success","GroupedBackground",4.5),("Warning","Surface",4.5),("Warning","GroupedBackground",4.5),("Danger","Surface",4.5),("Danger","GroupedBackground",4.5),("Danger","SurfaceMuted",3),("AccentColor","BrandSoft",7),("TextPrimary","KeypadKey",7)]
for a,b,m in pairs:
    r=[cr(C[a][i],C[b][i]) for i in range(4)]
    print(("OK  " if min(r)>=m else "FAIL"),a,b,m,["%.1f"%x for x in r])
for f in ("CallGreen","DangerFill","SidebarChoice"):
    print(f,"white glyph",["%.1f"%cr("FFFFFF",h) for h in C[f]], "vs bg",["%.1f"%cr(C["Background"][i],C[f][i]) for i in range(4)])
