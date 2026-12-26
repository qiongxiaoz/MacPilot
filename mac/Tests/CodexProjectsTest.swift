import Foundation

@main struct CodexProjectsTest {
    struct Grant: Decodable, Equatable {
        let path: String
        let device: UInt64
        let inode: UInt64
    }

    static func main() throws {
        let files=FileManager.default
        let root=files.temporaryDirectory.appendingPathComponent(UUID().uuidString,isDirectory:true)
        try files.createDirectory(at:root,withIntermediateDirectories:false)
        defer { try? files.removeItem(at:root) }
        func folder(_ name:String) throws -> URL {
            let url=root.appendingPathComponent(name,isDirectory:true)
            try files.createDirectory(at:url,withIntermediateDirectories:true)
            return url
        }

        var projects=CodexProjects()
        func command() throws -> [Grant] {
            let data=Data(try projects.command().utf8)
            let payload=try JSONDecoder().decode([String:[Grant]].self,from:data)
            return payload["codexProjects"]!
        }
        let empty=try command()
        precondition(empty.isEmpty)
        precondition(projects.add(URL(fileURLWithPath:"/")) == .invalid)
        precondition(projects.add(files.homeDirectoryForCurrentUser) == .invalid)
        precondition(projects.add(root.appendingPathComponent("missing")) == .invalid)
        let file=root.appendingPathComponent("file")
        try Data().write(to:file)
        precondition(projects.add(file) == .invalid)

        let first=try folder("first/Café")
        let second=try folder("second/手机")
        let duplicate=try folder("other/CAFE\u{301}")
        let alias=root.appendingPathComponent("alias")
        try files.createSymbolicLink(at:alias,withDestinationURL:first)
        precondition(projects.add(alias) == nil)
        precondition(projects.add(first) == .duplicate)
        precondition(projects.add(duplicate) == .duplicate)
        let initial=try command()
        precondition(initial.count == 1)
        let attrs=try files.attributesOfItem(atPath:first.path)
        let canonical=realpath(first.path,nil)!
        defer { free(canonical) }
        precondition(initial[0].path == String(cString:canonical))
        precondition(initial[0].inode == (attrs[.systemFileNumber] as? NSNumber)?.uint64Value)
        precondition(initial[0].device == (attrs[.systemNumber] as? NSNumber)?.uint64Value)
        precondition(projects.add(second) == nil)
        let both=try command()
        precondition(both.count == 2 && both[0] == initial[0])
        projects.revoke(both[1].path)
        let remaining=try command()
        precondition(remaining == initial)
        precondition(projects.add(second) == nil)

        // Keep the original inode alive, then put a different directory at the same path.
        try files.moveItem(at:first,to:root.appendingPathComponent("moved"))
        try files.createDirectory(at:first,withIntermediateDirectories:false)
        let valid=try command()
        precondition(valid == [both[1]] && projects.paths == [both[1].path])
        precondition(projects.add(first) == nil)
        let again=try command()
        precondition(again.count == 2 && again[1].inode != initial[0].inode)
        projects=CodexProjects()
        let cleared=try command()
        precondition(cleared.isEmpty)

        for index in 0..<64 {
            let candidate=try folder("project-\(index)")
            precondition(projects.add(candidate) == nil)
        }
        precondition(projects.add(second) == .full)
        let full=try command()
        precondition(full.count == 64)
        print("PASS project grants, directory identity, duplicate names, revocation and limit")
    }
}
